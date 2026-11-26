import org.yaml.snakeyaml.Yaml;

node {
    checkout scm
    // these are script global vars
    pipeutils = load("utils.groovy")
    pipecfg = pipeutils.load_pipecfg()
    libcloud = load("libcloud.groovy")
}

// Base URL through which to download artifacts
BUILDS_BASE_HTTP_URL = "https://builds.coreos.fedoraproject.org/prod/streams"

properties([
    pipelineTriggers([]),
    parameters([
      choice(name: 'STREAM',
             choices: pipeutils.get_streams_choices(pipecfg),
             description: 'CoreOS stream to build'),
      string(name: 'VERSION',
             description: 'Override default versioning mechanism',
             defaultValue: '',
             trim: true),
      string(name: 'ADDITIONAL_ARCHES',
             description: "Override additional architectures (space-separated). " +
                          "Use 'none' to only build for x86_64. " +
                          "Supported: ${pipeutils.get_supported_additional_arches().join(' ')}",
             defaultValue: "",
             trim: true),
      booleanParam(name: 'FORCE',
                   defaultValue: false,
                   description: 'Whether to force a rebuild'),
      booleanParam(name: 'EARLY_ARCH_JOBS',
                   defaultValue: false,
                   description: "Fork off the multi-arch jobs before all tests have run"),
      booleanParam(name: 'ALLOW_KOLA_UPGRADE_FAILURE',
                   defaultValue: false,
                   description: "Don't error out if upgrade tests fail (temporary)"),
      booleanParam(name: 'CLOUD_REPLICATION',
                   defaultValue: false,
                   description: 'Force cloud image replication for non-production'),
      string(name: 'COREOS_ASSEMBLER_IMAGE',
             description: 'Override coreos-assembler image to use',
             defaultValue: "",
             trim: true),
      booleanParam(name: 'KOLA_RUN_SLEEP',
                   defaultValue: false,
                   description: 'Wait forever at kola tests stage. Implies NO_UPLOAD'),
      booleanParam(name: 'NO_UPLOAD',
                   defaultValue: false,
                   description: 'Do not upload results to S3; for debugging purposes.'),
      choice(name: 'SKIP_UNTESTED_ARTIFACTS',
             choices: ['dynamic', 'yes', 'no'],
             description: 'Skip building and pushing any artifacts we do not CI test'),
      booleanParam(name: 'WAIT_FOR_RELEASE_JOB',
                   defaultValue: false,
                   description: 'Wait for the release job and propagate errors.'),
    ] + pipeutils.add_hotfix_parameters_if_supported()),
    buildDiscarder(logRotator(
        numToKeepStr: '100',
        artifactNumToKeepStr: '100'
    )),
    durabilityHint('PERFORMANCE_OPTIMIZED')
])

def build_description = "[${params.STREAM}][x86_64]"

// Reload pipecfg if a hotfix build was provided. The reason we do this here
// instead of loading the right one upfront is so that we don't modify the
// parameter definitions above and their default values.
if (params.PIPECFG_HOTFIX_REPO || params.PIPECFG_HOTFIX_REF) {
    node {
        pipecfg = pipeutils.load_pipecfg(params.PIPECFG_HOTFIX_REPO, params.PIPECFG_HOTFIX_REF)
        build_description = "[${params.STREAM}-${pipecfg.hotfix.name}][x86_64]"
    }
}

// runtime parameter always wins
def cosa_img = params.COREOS_ASSEMBLER_IMAGE
cosa_img = cosa_img ?: pipeutils.get_cosa_img(pipecfg, params.STREAM)
def additional_arches = []
if (params.ADDITIONAL_ARCHES != "none") {
    additional_arches = params.ADDITIONAL_ARCHES.split()
    additional_arches = additional_arches ?: pipeutils.get_additional_arches(pipecfg, params.STREAM)
}

def stream_info = pipecfg.streams[params.STREAM]

// Default to false, override with runtime param or stream_info
// runtime parameter always wins
def no_upload = params.NO_UPLOAD ?: stream_info.get('no_upload', false)

def skip_untested_artifacts = false
if (params.SKIP_UNTESTED_ARTIFACTS == "dynamic" ) {
    skip_untested_artifacts = pipeutils.should_we_skip_untested_artifacts(pipecfg)
} else if (params.SKIP_UNTESTED_ARTIFACTS == "yes" ) {
    skip_untested_artifacts = true
}

if (skip_untested_artifacts && stream_info.type == "production" ) {
    error("Cannot specify SKIP_UNTESTED_ARTIFACTS parameter for production streams")
}

// Grab any environment variables we should set
def container_env = pipeutils.get_env_vars_for_stream(pipecfg, params.STREAM)

// If we are a mechanical stream then we can pin packages but we
// don't maintain complete lockfiles so we can't build in strict mode.
def strict_build_param = stream_info.type == "mechanical" ? "" : "--strict"

// Note the supermin VM just uses 2G. The really hungry part is xz, which
// without lots of memory takes lots of time. For now we just hardcode these
// here; we can look into making them configurable through the template if
// developers really need to tweak them.
// XXX bump an extra 2G (to 10.5) because of an error we are seeing in
// testiso: https://github.com/coreos/fedora-coreos-tracker/issues/1339
def cosa_memory_request_mb = 10.5 * 1024 as Integer

// Now that we've established the memory constraint based on xz above, derive
// kola parallelism from that. We leave 512M for overhead and VMs are at most
// 1.5G each (in general; root reprovisioning tests require 4G which is partly
// why we run them separately).
// XXX: https://github.com/coreos/coreos-assembler/issues/3118 will make this
// cleaner
def ncpus = ((cosa_memory_request_mb - 512) / 1536) as Integer

boolean build_in_konflux = stream_info.get("build_in_konflux", false)

// Validate and get Konflux configuration if build_in_konflux is enabled
def konflux = build_in_konflux ?
    pipeutils.validate_konflux_config(pipecfg, stream_info, params.STREAM) :
    [:]

echo "Waiting for build-${params.STREAM} lock"
currentBuild.description = "${build_description} Waiting"

// declare these early so we can use them in `finally` block
def newBuildID, basearch
// these are only set when building in Konflux; declare them early so that
// non-Konflux builds can still reference them when passing empty values
// to the multi-arch and release jobs
def konflux_oci_image = ""
def konflux_snapshot = ""

// matches between build/build-arch job
def timeout_mins = 300

if (params.WAIT_FOR_RELEASE_JOB) {
    // Waiting for the release job effectively means waiting for all the build-
    // arch jobs we trigger to finish. While we do overlap in execution (by
    // a lot when EARLY_ARCH_JOBS is set), let's just simplify and add its
    // timeout value to ours to account for this. Add 30 minutes more for the
    // release job itself.
    timeout_mins += timeout_mins + 30
}

def recent_commits_to_lockfiles() {
    shwrapRc('''
    [ -z "$(ls ./src/config/manifest-lock.* 2>/dev/null)" ] && exit 1 # no lockfiles exist
    # Temporary assignment to a particular file:
    last_log=$(git -C ./src/config/ log -1 --format="%ct" manifest-lock.*)
    echo "Last commit: $(date -ud @$last_log)"
    # Number of minutes to check
    n=120
    current_time=$(date +%s)
    minutes_ago=$(( current_time - ( 60 * n ) ))
    # Check if git log was run within the last n minutes
    if (( last_log > minutes_ago )); then
        echo "Last log < $n minutes; implementing --with-cosa-overrides"
        exit 0
    else
        exit 1
    fi
    ''')
}

lock(resource: "build-${params.STREAM}") {
    cosaPod(cpu: "${ncpus}",
            memory: "${cosa_memory_request_mb}Mi",
            image: cosa_img,
            env: container_env,
            serviceAccount: "jenkins") {
    timeout(time: timeout_mins, unit: 'MINUTES') {
    try {

        basearch = shwrapCapture("cosa basearch")
        currentBuild.description = "${build_description} Running"

        // this is defined IFF we *should* and we *can* upload to S3
        def s3_stream_dir

        if (pipecfg.s3 && pipeutils.AWSBuildUploadCredentialExists()) {
            s3_stream_dir = pipeutils.get_s3_streams_dir(pipecfg, params.STREAM)
        }

        // Now, determine if we should do any uploads to remote s3 buckets or clouds
        // Don't upload if the user told us not to or we're debugging with KOLA_RUN_SLEEP
        def uploading = false
        if (s3_stream_dir && (!no_upload || params.KOLA_RUN_SLEEP)) {
            uploading = true
        }

        // add any additional root CA cert before we do anything that fetches
        pipeutils.addOptionalRootCA()

        def (url, ref) = pipeutils.get_source_config_for_stream(pipecfg, params.STREAM)
        def src_config_commit = shwrapCapture("git ls-remote ${url} refs/heads/${ref} | cut -d \$'\t' -f 1")

        def yumrepos = pipecfg.source_config.yumrepos ? "--yumrepos ${pipecfg.source_config.yumrepos}" : ""
        def yumrepos_ref = pipecfg.source_config.yumrepos_ref ? "--yumrepos-branch ${pipecfg.source_config.yumrepos_ref}" : ""
        def variant = stream_info.variant ? "--variant ${stream_info.variant}" : ""

        stage('Init') {
            shwrap("""
            cosa init --force --branch ${ref} --commit=${src_config_commit} ${yumrepos} ${yumrepos_ref} ${variant} ${url}
            """)

            // for now, just use the PVC to keep cache.qcow2 in a stream-specific dir
            def cache_img = "/srv/prod/${params.STREAM}/cache.qcow2"
            shwrap("""
            mkdir -p \$(dirname ${cache_img})
            ln -s ${cache_img} cache/cache.qcow2
            """)

            // If the cache img is larger than 7G, then nuke it. Otherwise
            // it'll just keep growing and we'll hit ENOSPC. It'll get rebuilt.
            shwrap("""
            if [ -f ${cache_img} ] && [ \$(du ${cache_img} | cut -f1) -gt \$((1024*1024*7)) ]; then
                rm -vf ${cache_img}
            fi
            """)
        }

        // Determine parent version/commit information
        def parent_version = ""
        if (s3_stream_dir) {
            pipeutils.aws_s3_cp_allow_noent("s3://${s3_stream_dir}/releases.json", "releases.json")
            if (utils.pathExists("releases.json")) {
                def releases = readJSON file: "releases.json"
                // check if there's a previous release we should use as parent
                for (release in releases["releases"].reverse()) {
                    def oci_image = release["oci-images"].find{ image -> image["architecture"] == basearch }
                    if (oci_image != null) {
                        parent_version = release["version"]
                        break
                    }
                }
            }
        }

        // buildfetch previous build info
        stage('BuildFetch') {
            if (s3_stream_dir) {
                pipeutils.shwrapWithAWSBuildUploadCredentials("""
                cosa buildfetch --arch=${basearch} \
                    --url s3://${s3_stream_dir}/builds \
                    --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG}
                """)
                if (parent_version != "") {
                    // also fetch the parent version; this is used by cosa to do the diff
                    pipeutils.shwrapWithAWSBuildUploadCredentials("""
                    cosa buildfetch --arch=${basearch} \
                        --build ${parent_version} \
                        --url s3://${s3_stream_dir}/builds \
                        --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG}
                    """)
                }
            }
        }


        def prevBuildID = null
        if (utils.pathExists("builds/latest")) {
            prevBuildID = shwrapCapture("readlink builds/latest")
        }

        def overrides_fetch_param = ""

        def parent_arg = ""
        if (parent_version != "") {
            parent_arg = "--parent-build ${parent_version}"
        }

        def buildID = null
        if (build_in_konflux) {
            // Like `cosa build ostree`, compute the build ID upfront and
            // skip the Konflux build and import if it already exists.
            def konflux_build_exists = false
            if (should_use_versionary()) {
                def container_file = stream_info.get('container_file') ? "--file ${stream_info.get('container_file')}" : ""
                buildID = shwrapCapture("cosa build --compute-version-only --versionary ${container_file}")
                if (utils.pathExists("builds/${buildID}/${basearch}")) {
                    echo "Build ${buildID} (${basearch}) already exists; skipping Konflux build and import"
                    konflux_build_exists = true
                }
            }

            // Check for existing Konflux snapshot or trigger a new build
            stage('Build in Konflux') {
                def component_name = stream_info.konflux_application
                echo "Checking for existing validated Konflux snapshot for component: ${component_name}, commit: ${src_config_commit}"

                // Check if a validated snapshot already exists for this commit
                def existing_snapshot = pipeutils.find_validated_konflux_snapshot(
                    konflux_config: konflux,
                    component_name: component_name,
                    commit_sha: src_config_commit
                )

                if (existing_snapshot.found) {
                    echo "Skipping Konflux build - using existing snapshot: ${existing_snapshot.name}"
                    konflux_snapshot = existing_snapshot.name
                    konflux_oci_image = existing_snapshot.container_image
                } else {
                    // No existing snapshot - trigger a new build
                    echo "No existing snapshot found. Triggering Konflux build for component: ${component_name}"
                    def trigger_result = pipeutils.trigger_konflux_build(konflux, component_name)

                    // Wait for the Snapshot to be ready
                    def snapshot = pipeutils.wait_for_konflux_pipelinerun(
                        konflux_config: konflux,
                        component_name: component_name,
                        trigger_time: trigger_result.trigger_time,
                        commit_sha: src_config_commit
                    )
                    konflux_snapshot = snapshot.name
                    konflux_oci_image = snapshot.container_image

                    // Verify the commit SHA from Konflux matches what we used for cosa init
                    if (snapshot.commit_sha != src_config_commit) {
                        echo "WARNING: Konflux build commit SHA (${snapshot.commit_sha}) does not match the commit used for cosa init (${src_config_commit}). Re-running cosa init with the Konflux commit."
                        src_config_commit = snapshot.commit_sha
                        shwrap("""
                        cosa init --force --branch ${ref} --commit=${src_config_commit} ${yumrepos} ${yumrepos_ref} ${variant} ${url}
                        """)
                    }
                }
                echo "Konflux build completed. Snapshot: ${konflux_snapshot}, Container image: ${konflux_oci_image}, Commit: ${src_config_commit}"
            }

            if (!konflux_build_exists) {
                stage("Import Konflux image") {
                    def result = pipeutils.import_konflux_oci_image(
                        oci_image: konflux_oci_image,
                        konflux_config: konflux,
                        parent_arg: parent_arg,
                        stream: params.STREAM
                    )
                }
            }
        } else {
            // fetch from repos for the current build
            stage('Fetch') {
                // Dont run this for production builds
                if (recent_commits_to_lockfiles() == 0 && stream_info.type != "production" ) {
                    shwrap("python3 /usr/lib/coreos-assembler/download-overrides.py")
                    overrides_fetch_param = "--with-cosa-overrides"
                }
                shwrap("cosa fetch ${overrides_fetch_param} ${strict_build_param}")
            }

            stage('Build OSTree') {
                def version_arg = ""
                def container_file = ""
                if (params.VERSION) {
                    version_arg = "--version ${params.VERSION}"
                } else {
                    if (should_use_versionary()) {
                        version_arg = "--versionary"
                    }
                }
                if (stream_info.get('container_file')) {
                    container_file = "--file ${stream_info.get('container_file')}"
                }
                def force = params.FORCE ? "--force" : ""
                // Downstream we need a pull secret to pull the boot
                // builder image from either registry.stage.redhat.io
                // or registry.redhat.io.
                def pull_secret_name = stream_info.get('builder_pull_secret') ?: pipecfg.misc?.builder_pull_secret ?: ""
                pipeutils.withOptionalRegistryPullCredential([file(variable: 'REGISTRY_AUTH_FILE',
                                                                   credentialsId: pull_secret_name)]) {
                    shwrap("""
                    cosa shell -- env REGISTRY_AUTH_FILE=\${REGISTRY_AUTH_FILE:-} \
                        cosa build ostree ${strict_build_param} ${container_file} --skip-prune ${force} ${version_arg} ${parent_arg}
                    """)
                }
            }
            buildID = shwrapCapture("readlink builds/latest")
        }

        if (prevBuildID == buildID) {
            currentBuild.result = 'SUCCESS'
            currentBuild.description = "${build_description} 💤 (no new build)"

            // Nothing changed since the latest build. Check if it's missing
            // some arches and retrigger `build-arch` only for the missing
            // arches, and the follow-up `release` job. Match the exact src
            // config commit that was used. But only do this if there isn't
            // already outstanding work in progress for that build ID. Skip if
            // not uploading since it's required for multi-arch.
            if (uploading && !buildid_has_work_pending(buildID, additional_arches)) {
                def builds = readJSON file: "builds/builds.json"
                assert buildID == builds.builds[0].id
                def missing_arches = additional_arches - builds.builds[0].arches
                if (missing_arches) {
                    def meta = readJSON(text: shwrapCapture("cosa meta --build=${buildID} --dump"))
                    def rev = meta["coreos-assembler.container-config-git"]["commit"]
                    currentBuild.description = "${build_description} 🔨 ${buildID}"
                    // Run the mArch jobs and wait. We wait here because if they fail
                    // we don't want to bother running the release job again since the
                    // goal is to get a complete build.
                    run_multiarch_jobs(missing_arches, rev, buildID, konflux_oci_image, cosa_img, true)
                    if (stream_info.type != "production") {
                        run_release_job(buildID, konflux_snapshot)
                    }
                }
            }

            // And we're done!
            return
        }

        newBuildID = buildID
        currentBuild.description = "${build_description} ⚡ ${newBuildID}"

        // Insert the parent info into meta.json so we can display it in
        // the release browser and for sanity checking
        if (parent_version) {
            shwrap("""
            cosa meta --set fedora-coreos.parent-version=${parent_version}
            """)
        }

        pipeutils.tryWithMessagingCredentials() {
            shwrap("""
            /usr/lib/coreos-assembler/fedmsg-broadcast --fedmsg-conf=\${FEDORA_MESSAGING_CONF} \
                build.state.change --build ${newBuildID} --basearch ${basearch} --stream ${params.STREAM} \
                --build-dir ${BUILDS_BASE_HTTP_URL}/${params.STREAM}/builds/${newBuildID}/${basearch} \
                --state STARTED
            """)
        }

        // Build artifacts (including QEMU)
        stage("Build Artifacts") {
            pipeutils.build_artifacts(pipecfg, params.STREAM, basearch, skip_untested_artifacts)

            // Stop the build if the kernel + kernel-rt versions do not match.
            // This check runs on x86_64 RHCOS builds only.
            // NOTE: This approach only checks the legacy extensions and not the new extensions
            // container. This check can be removed for 9.3+ builds when we drop the legacy
            // oscontainer as the versions will be matched using `match-base-evr` in `extensions.yaml`.
            if (stream_info.check_kernel_rt_mismatch_rhcos) {
                echo("Verifying kernel + kernel-rt versions match")
                def build_meta = [readJSON(file: "builds/latest/${basearch}/commitmeta.json"), readJSON(file: "builds/latest/${basearch}/meta.json")]
                def kernel_version = build_meta[0]['ostree.linux'].split('.el')[0]
                def kernel_rt_version = build_meta[1]['extensions']['manifest']['kernel-rt-core'].split('.rt')[0]
                assert kernel_version == kernel_rt_version : "kernel-rt version: ${kernel_rt_version} does not match kernel version: ${kernel_version}"
            }
        }

        // This is a temporary hack to help debug https://github.com/coreos/fedora-coreos-tracker/issues/1108.
        if (params.KOLA_RUN_SLEEP) {
            echo "Hit KOLA_RUN_SLEEP; going to sleep..."
            shwrap("sleep infinity")
            throw new Exception("unreachable")
        }

        // Run Kola Tests
        stage("Kola") {
            def n = ncpus - 1 // remove 1 for upgrade test
            kola(cosaDir: env.WORKSPACE, parallel: n, arch: basearch,
                 skipUpgrade: pipecfg.hacks?.skip_upgrade_tests,
                 allowUpgradeFail: params.ALLOW_KOLA_UPGRADE_FAILURE,
                 skipSecureBoot: pipecfg.hotfix?.skip_secureboot_tests_hack,
                 skipKolaTags: stream_info.skip_kola_tags)
        }

        // If desired let's go ahead and archive+fork the multi-arch jobs
        if (params.EARLY_ARCH_JOBS && uploading) {
            archive_ostree(newBuildID, basearch, s3_stream_dir)
            run_multiarch_jobs(additional_arches, src_config_commit, newBuildID, konflux_oci_image, cosa_img, false)
        }

        // Run kola testiso tests if supported (legacy). On older releases testiso
        // tests were run separately from other kola tests. If we are on one of those
        // releases run testiso tests now.
        if (shwrapCapture("cosa meta --get-value images.live-iso") != "None" && utils.isTestisoSupported()) {
            if (pipecfg.hacks?.skip_uefi_tests_on_older_rhcos &&
                (params.STREAM in ['4.6', '4.7', '4.8', '4.9'])) {
                // UEFI tests on x86_64 seem to fail on older RHCOS. skip UEFI tests here.
                stage("Kola:TestISO") {
                    kolaTestIso(cosaDir: env.WORKSPACE, arch: basearch,
                                skipUEFI: true,
                                skipSecureBoot: pipecfg.hotfix?.skip_secureboot_tests_hack)
                }
            } else {
                stage("Kola:TestISO") {
                    kolaTestIso(cosaDir: env.WORKSPACE, arch: basearch,
                                skipSecureBoot: pipecfg.hotfix?.skip_secureboot_tests_hack)
                }
            }
        }

        // Upload to relevant clouds
        // XXX: we don't support cloud uploads yet for hotfixes
        if (uploading && !pipecfg.hotfix && !stream_info.skip_cloud_uploads) {
            stage('Cloud Upload') {
                libcloud.upload_to_clouds(pipecfg, basearch, newBuildID, params.STREAM)
            }
        }

        // If we didn't do an early archive and start multi-arch
        // jobs let's go ahead and do those pieces now
        if (!params.EARLY_ARCH_JOBS && uploading) {
            archive_ostree(newBuildID, basearch, s3_stream_dir)
            run_multiarch_jobs(additional_arches, src_config_commit, newBuildID, konflux_oci_image, cosa_img, false)
        }

        stage('Archive') {
            // lower to make sure we don't go over and account for overhead
            pipeutils.withXzMemLimit(cosa_memory_request_mb - 256) {
                shwrap("cosa compress")
            }

            if (uploading) {
                def acl = pipecfg.s3.acl ?: 'public-read'
                pipeutils.shwrapWithAWSBuildUploadCredentials("""
                cosa buildupload --skip-builds-json --arch=${basearch} s3 \
                    --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG} \
                    --acl=${acl} ${s3_stream_dir}/builds
                """)
            }
        }

        // These steps interact with Fedora Infrastructure/Releng for
        // signing of artifacts. They must be run after the archive stage
        // because the artifacts are pulled from their S3 locations.
        if (uploading) {
            stage('Sign Images') {
                pipeutils.tryWithMessagingCredentials() {
                    pipeutils.signImages(params.STREAM, newBuildID, basearch, s3_stream_dir)
                }
            }
        }

        // For now, we auto-release all non-production streams builds. That
        // way, we can e.g. test testing-devel AMIs easily. NOTE: this
        // was moved to go before triggering upgrade tests because
        // the upgrade tests wait for a the release job lock to be
        // released before continuing so that they can test upgrading
        // from the actual containers pushed to the registry and signed.
        if (uploading && stream_info.type != "production") {
            run_release_job(newBuildID, konflux_snapshot)
        }

        // Now that the metadata is uploaded go ahead and kick off some followup tests.
        if (uploading) {
            stage('Cloud Tests') {
                pipeutils.run_cloud_tests(pipecfg, params.STREAM, newBuildID,
                                          cosa_img, basearch, src_config_commit)
            }
            if (pipecfg.misc?.run_extended_upgrade_test_fcos) {
                stage('Upgrade Tests') {
                    pipeutils.run_fcos_upgrade_tests(pipecfg, params.STREAM, newBuildID,
                                                     cosa_img, basearch, src_config_commit)
                }
            }
        }

        currentBuild.result = 'SUCCESS'

} catch (e) {
    currentBuild.result = 'FAILURE'
    throw e
} finally {
    def color
    def stream = params.STREAM
    if (pipecfg.hotfix) {
        stream += "-${pipecfg.hotfix.name}"
    }
    def message = "[${stream}][${basearch}] #${env.BUILD_NUMBER} <${env.BUILD_URL}|:jenkins:> <${env.RUN_DISPLAY_URL}|:ocean:>"

    if (currentBuild.result == 'SUCCESS') {
        if (!newBuildID) {
            // SUCCESS, but no new builds? Must've been a no-op
            return
        }
        message = ":sparkles: ${message}"
    } else if (currentBuild.result == 'UNSTABLE') {
        message = ":warning: ${message}"
    } else {
        message = ":fire: ${message}"
    }

    if (newBuildID) {
        message = "${message} (${newBuildID})"
    }

    echo message
    pipeutils.trySlackSend(message: message)
    pipeutils.tryWithMessagingCredentials() {
        shwrap("""
        /usr/lib/coreos-assembler/fedmsg-broadcast --fedmsg-conf=\${FEDORA_MESSAGING_CONF} \
            build.state.change --build ${newBuildID} --basearch ${basearch} --stream ${params.STREAM} \
            --build-dir ${BUILDS_BASE_HTTP_URL}/${params.STREAM}/builds/${newBuildID}/${basearch} \
            --state FINISHED --result ${currentBuild.result}
        """)
    }
}}}} // finally, cosaPod, timeout, and locks finish here

// This does an early archive of just the OSTree. This has the desired side
// effect of reserving our build ID before we fork off multi-arch builds.
def archive_ostree(version, basearch, s3_stream_dir) {
    stage('Archive OSTree') {
        def acl = pipecfg.s3.acl ?: 'public-read'
        // run with --force here in case the previous run of the
        // pipeline died in between buildupload and bump_builds_json()
        pipeutils.shwrapWithAWSBuildUploadCredentials("""
        cosa buildupload --force --skip-builds-json --artifact=ostree \
            s3 --aws-config-file=\${AWS_BUILD_UPLOAD_CONFIG} \
            --acl=${acl} ${s3_stream_dir}/builds
        """)
        pipeutils.bump_builds_json(
            params.STREAM,
            version,
            basearch,
            s3_stream_dir,
            acl)
    }
}

def run_multiarch_jobs(arches, src_commit, version, src_oci, cosa_img, wait) {
    stage('Fork Multi-Arch Builds') {
        parallel arches.collectEntries{arch -> [arch, {
            // We pass in FORCE=true here since if we got this far we know
            // we want to do a build even if the code tells us that there
            // are no apparent changes since the previous commit.
            build job: 'build-arch', wait: wait, parameters: [
                booleanParam(name: 'FORCE', value: true),
                booleanParam(name: 'ALLOW_KOLA_UPGRADE_FAILURE', value: params.ALLOW_KOLA_UPGRADE_FAILURE),
                string(name: 'SKIP_UNTESTED_ARTIFACTS', value: params.SKIP_UNTESTED_ARTIFACTS),
                string(name: 'SRC_CONFIG_COMMIT', value: src_commit),
                string(name: 'KONFLUX_IMAGE', value: src_oci),
                string(name: 'COREOS_ASSEMBLER_IMAGE', value: cosa_img),
                string(name: 'STREAM', value: params.STREAM),
                string(name: 'VERSION', value: version),
                string(name: 'ARCH', value: arch),
            ] + ((params.PIPECFG_HOTFIX_REPO) ? [
                string(name: 'PIPECFG_HOTFIX_REPO', value: params.PIPECFG_HOTFIX_REPO),
                string(name: 'PIPECFG_HOTFIX_REF', value: params.PIPECFG_HOTFIX_REF)
            ] : [])
        }]}
    }
}

def run_release_job(buildID, konflux_snapshot = "") {
    stage('Publish') {
        // For FCOS development/mechanical builds, we will allow missing architectures for flexibility.
        // However, for RHCOS, we can keep the default behavior of not allowing missing architectures.
        def allow_missing = (pipecfg.misc?.allow_missing_architectures_when_autotriggering_release_job) ?: false
        
        build job: 'release', wait: params.WAIT_FOR_RELEASE_JOB, parameters: [
            string(name: 'STREAM', value: params.STREAM),
            string(name: 'ADDITIONAL_ARCHES', value: params.ADDITIONAL_ARCHES),
            string(name: 'VERSION', value: buildID),
	    string(name: 'KONFLUX_SNAPSHOT', value: konflux_snapshot),
            booleanParam(name: 'ALLOW_MISSING_ARCHES', value: allow_missing),
            booleanParam(name: 'CLOUD_REPLICATION', value: params.CLOUD_REPLICATION),
        ] + ((params.PIPECFG_HOTFIX_REPO) ? [
            string(name: 'PIPECFG_HOTFIX_REPO', value: params.PIPECFG_HOTFIX_REPO),
            string(name: 'PIPECFG_HOTFIX_REF', value: params.PIPECFG_HOTFIX_REF)
        ] : [])
    }
}

def buildid_has_work_pending(buildID, arches) {
    def locked = true
    // these locks match the ones in the release job 
    def locks = arches.collect{[resource: "release-${buildID}-${it}"]}
    lock(resource: "release-${params.STREAM}", extra: locks, skipIfLocked: true) {
        // NB: `return` here wouldn't actually return from the function
        locked = false
    }
    return locked
}

// A function to tell us if we should use versionary for the
// build versioning or not. Right now we tightly couple this to
// if a versionary script exists in the src/config repo.
def should_use_versionary() {
    if (shwrapRc("test -f src/config/versionary") == 0) {
        return true
    } else {
        return false
    }
}
