def commit, shortcommit

node {
    checkout scm
    // these are script global vars
    pipeutils = load("utils.groovy")
    pipecfg = pipeutils.load_pipecfg()
}

properties([
    parameters([
      choice(name: 'RELEASE',
             choices: pipeutils.get_streams_choices(pipecfg, true),
             description: 'CoreOS stream to build'),
      string(name: 'FROM',
             description: 'Image FROM',
             defaultValue: '',
             trim: true),
      string(name: 'ARCHES',
             description: 'Space-separated list of target architectures',
             defaultValue: "x86_64 aarch64 ppc64le s390x",
             trim: true),
      string(name: 'COREOS_ASSEMBLER_IMAGE',
             description: 'Override the coreos-assembler image to use',
             defaultValue: "quay.io/coreos-assembler/coreos-assembler:latest",
             trim: true),
      string(name: 'NODE_IMAGE',
             description: 'Pre-built node image pullspec (e.g. quay.io/repo@sha256:abc...). When set, skips build stages.',
             defaultValue: '',
             trim: true),
      string(name: 'EXTENSIONS_IMAGE',
             description: 'Pre-built extensions image pullspec (e.g. quay.io/repo@sha256:def...). Required when NODE_IMAGE is set.',
             defaultValue: '',
             trim: true),
      string(name: 'PRIORITY',
             description: 'Lock queue priority see: https://github.com/jenkinsci/lockable-resources-plugin#lock-queue-priority',
             defaultValue: '0',
             trim: true),
    ]+ pipeutils.add_hotfix_parameters_if_supported()),
    buildDiscarder(logRotator(
        numToKeepStr: '100',
        artifactNumToKeepStr: '100'
    )),
    durabilityHint('PERFORMANCE_OPTIMIZED')
])

def build_description = "[${params.RELEASE}]"

// Reload pipecfg if a hotfix build was provided. The reason we do this here
// instead of loading the right one upfront is so that we don't modify the
// parameter definitions above and their default values.
if (params.PIPECFG_HOTFIX_REPO || params.PIPECFG_HOTFIX_REF) {
    node {
        pipecfg = pipeutils.load_pipecfg(params.PIPECFG_HOTFIX_REPO, params.PIPECFG_HOTFIX_REF)
        build_description = "[${params.RELEASE}-${pipecfg.hotfix.name}]"
    }
}

def stream_info = pipecfg.ocp_node_builds.release[params.RELEASE]
def skip_brew_upload = stream_info.skip_brew_upload ?: false
def src_config_ref = stream_info.source_config.ref
def src_config_url = stream_info.source_config.url

// Null-safe reads: on the very first run after these params are introduced,
// Jenkins has not registered them yet and `params.*` would be null. In Groovy
// `null != ''` is true, which would wrongly enable skip-build mode and then
// NPE on .split(). Same defensive pattern as `params.FROM ?:` below.
def node_image = params.NODE_IMAGE ?: ''
def extensions_image = params.EXTENSIONS_IMAGE ?: ''
def queue_priority =  params.PRIORITY.toInteger()

def skip_build = false
if (node_image != '' || extensions_image != '') {
    skip_build = true
    queue_priority = 100
    if (node_image == '' || extensions_image == '') {
        error("NODE_IMAGE and EXTENSIONS_IMAGE must both be set if either is set.")
    }
    if (!node_image.contains('@sha256:') || !extensions_image.contains('@sha256:')) {
        error("NODE_IMAGE and EXTENSIONS_IMAGE must be digest pullspecs (repo@sha256:...)")
    }
}

def basearches = params.ARCHES.split() as Set
def timeout_mins = 300

// Soft per-stage time budgets (minutes). Exceeding a soft budget marks
// the build UNSTABLE with a console warning but does NOT abort the stage.
// The global hard timeout (sum of all budgets) is the only thing that
// can abort execution.
def stage_budgets = [
    'Build Node Image':       20,
    'Build Extensions Image': 20,
    'Run Tests':              15,
    'Brew Upload':            10,
    'Release Manifests':      10,
]
def global_timeout_mins = stage_budgets.values().sum()

def cosa_img = params.COREOS_ASSEMBLER_IMAGE
// Derive the stream class once so both node and extensions builds use
// the `io.openshift.os.streamclass` label. The streamclass is based on
// the rhel major version and is used by the MCO to later select the right
// image stream when multiple RHEL versions coexist.
def rhel_version = params.RELEASE.split('-')[1]
def rhel_major = rhel_version.split('\\.')[0]
def stream_class = "rhel-${rhel_major}"
def stream_class_label = "io.openshift.os.streamclass=${stream_class}"

// Derive the build-args file for labels.json and OCI LABELs.
// RELEASE is e.g. "4.22-9.8" or "4.22-c9s".
def build_args_file = "build-args-${params.RELEASE}.conf"

// Get the tag that's unique
def unique_tag = ""

lock(resource: "build-node-image", priority: queue_priority) {
    // building actually happens on builders so we don't need much resources
    // for the building, but we do run x86_64 kola tests in the COSA pod here
    // so we need resources for that.
    cosaPod(image: params.COREOS_ASSEMBLER_IMAGE,
            memory: "6Gi", cpu: "3", kvm: true,
            serviceAccount: "jenkins",
            secrets: ["brew-keytab", "brew-ca:ca.crt:/etc/pki/ca.crt",
                      "koji-conf:koji.conf:/etc/koji.conf",
                      "krb5-conf:krb5.conf:/etc/krb5.conf"]) {
    timeout(time: global_timeout_mins, unit: 'MINUTES') {

        def registry_staging_repo
        def registry_staging_tags
        def registry_prod_repo
        def registry_prod_tags
        def node_image_manifest_digest
        def extensions_image_manifest_digest
        def image_repo

        try {

        def output = shwrapCapture("git ls-remote ${src_config_url} ${src_config_ref}")
        commit = output.substring(0,40)
        shortcommit = commit.substring(0,7)
        build_description  = "${build_description} ${src_config_ref}@${shortcommit}"
        currentBuild.description = "${build_description} Running"

        // Get the list of requested architectures to build for
        def allowed_arches = (pipecfg.ocp_node_builds.release[params.RELEASE]?.arches ?: []) as Set
        def requested_arches = params.ARCHES.split() as Set
        // Use requested_arches if allowed_arches is []
        def arches = allowed_arches
            ? requested_arches.intersect(allowed_arches)
            : requested_arches
        assert arches : "No valid architectures selected! Allowed: ${allowed_arches}, Requested: ${requested_arches}"

        def archinfo = arches.collectEntries{[it, [:]]}
        def now = java.time.LocalDateTime.now()
        def timestamp = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm"))
        (registry_staging_repo, registry_staging_tags, registry_prod_repo, registry_prod_tags) = pipeutils.get_ocp_node_registry_repo(pipecfg, params.RELEASE, timestamp)

        for (tag in registry_prod_tags) {
            if (tag.contains(timestamp)) {
                if (unique_tag != "") {
                    error("Multiple unique tags found: ${registry_prod_tags}")
                }
                unique_tag = tag
            }
        }

        // `staging_tags` is a list to stay consistent with the `prod` objects,
        // but we only need a single tag here since it's used solely for storing
        // intermediary images before they are referenced in a multi-arch manifest.
        def registry_staging_tag = registry_staging_tags[0]

        def v2s2 = pipecfg.ocp_node_builds.registries.prod.v2s2 ?: false
        // add any additional root CA cert before we do anything that fetches
        pipeutils.addOptionalRootCA()

        def yumrepos_file = ""

        // Stages shared between the build and skip-build paths. Groovy
        // closures capture by reference, so image_repo / digest variables
        // will have the correct values at call time.
        def do_tests = {
            if (stream_info.run_test != false) {
                pipeutils.stageWithTimeoutWarning('Run Tests', stage_budgets['Run Tests']) {
                    withCredentials([file(credentialsId: 'oscontainer-push-registry-secret', variable: 'REGISTRY_AUTH_FILE')]) {
                        def openshift_stream = params.RELEASE.split("-")[0]
                        def rhel_stream = "rhel-" + params.RELEASE.split("-")[1]

                        parallel basearches.collectEntries { arch ->
                            [arch, {
                                // Define the sequence of cosa commands as a closure to avoid repetition.
                                def executeCosaCommands = { boolean isRemote ->
                                    // 'cosa init' exits with an error due to missing resources in openshift/os
                                    // as this repo isn't a coreos-config style repo anymore.
                                    // See https://github.com/coreos/coreos-assembler/issues/4239
                                    // We ignore errors with `|| true`
                                    // While we could fix this in cosa this whole thing will move to Konflux in
                                    // the near future anyway
                                    shwrap("""
                                        set +o pipefail
                                        cosa init https://github.com/openshift/os --branch release-${openshift_stream} --force || true
                                    """)

                                    // sync across the auth credentials to remote sessions
                                    utils.syncCredentialsIfInRemoteSession(['REGISTRY_AUTH_FILE'])
                                    // Download the node image we just built
                                    def skopeo_arch_override = pipeutils.rpm_to_go_arch(arch)
                                    shwrap("""
                                        cosa shell skopeo copy --retry-times 5                              \
                                            --override-arch ${skopeo_arch_override}                         \
                                            --authfile $REGISTRY_AUTH_FILE                                  \
                                            docker://${image_repo}@${node_image_manifest_digest}            \
                                            oci-archive:./openshift-${arch}.ociarchive
                                    """)

                                    // Determine the RHCOS build ID that the node image was based on
                                    def build_id = shwrapCapture("""
                                        cosa shell skopeo inspect oci-archive:./openshift-${arch}.ociarchive |
                                            jq -r '.Labels.["org.opencontainers.image.version"]'
                                    """)

                                    // The 'cosa shell' prefix directs commands to the correct execution environment:
                                    // the remote session if active, or the local container otherwise.
                                    def s3_dir = pipeutils.get_s3_streams_dir(pipecfg, rhel_stream)
                                    pipeutils.shwrapWithAWSBuildUploadCredentials("""
                                        cosa shell mkdir -p tmp
                                        cosa buildfetch \
                                            --arch=$arch --artifact qemu --url=s3://${s3_dir}/builds \
                                            --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG} --build=${build_id}
                                    """)

                                    shwrap("cosa decompress --build ${build_id}")

                                    // Export extensions image as OCI archive for kola tests
                                    if (extensions_image_manifest_digest) {
                                        shwrap("""
                                            mkdir -p tmp
                                            cosa shell skopeo copy --override-arch ${skopeo_arch_override} \\
                                                --authfile \$REGISTRY_AUTH_FILE \\
                                                docker://${image_repo}@${extensions_image_manifest_digest} \\
                                                oci-archive:tmp/extensions.ociarchive
                                        """)
                                    }

                                    kola(
                                        cosaDir: WORKSPACE,
                                        build: build_id,
                                        arch: arch,
                                        skipUpgrade: true,
                                        extraArgs: "--tag openshift --oscontainer openshift-${arch}.ociarchive --denylist-stream ${params.RELEASE}"
                                    )
                                }

                                // Conditional execution based on architecture
                                if (arch != 'x86_64') {
                                    // Conditionally create the remote session only if the architecture is NOT x86_64.
                                    pipeutils.withPodmanRemoteArchBuilder(arch: arch) {
                                        def session = pipeutils.makeCosaRemoteSession(
                                            expiration: "${timeout_mins}m",
                                            image: cosa_img,
                                            workdir: WORKSPACE
                                        )
                                        withEnv(["COREOS_ASSEMBLER_REMOTE_SESSION=${session}"]) {
                                            // Execute the commands within the remote session context.
                                            executeCosaCommands(true)
                                        }
                                    }
                                } else {
                                    // For x86_64, execute the commands directly without a remote session.
                                    executeCosaCommands(false)
                                }
                            }]
                        }
                    }
                }
            }
        }

        def do_brew = {
            if (!skip_brew_upload) {
                withCredentials([file(credentialsId: 'oscontainer-push-registry-secret', variable: 'REGISTRY_AUTH_FILE')]) {
                    pipeutils.stageWithTimeoutWarning('Brew Upload', stage_budgets['Brew Upload']) {
                        pipeutils.brew_upload(arches, params.RELEASE, image_repo, node_image_manifest_digest,
                                              extensions_image_manifest_digest, timestamp, pipecfg)
                    }
                }
            }
        }

        if (skip_build) {
            def node_parts = node_image.split('@', 2)
            image_repo = node_parts[0]
            node_image_manifest_digest = node_parts[1]

            def ext_parts = extensions_image.split('@', 2)
            extensions_image_manifest_digest = ext_parts[1]

            build_description = "${build_description} [pre-built]"
            currentBuild.description = "${build_description} Running"

            do_tests()
            do_brew()
        } else {
            if (stream_info.yumrepo?.url) {
                stage('Init') {
                    shwrap("git clone ${stream_info.yumrepo.url} yumrepos")
                    for (repo in stream_info.yumrepo.files) {
                        shwrap("cat yumrepos/${repo} >> all.repo")
                    }
                    yumrepos_file = shwrapCapture("realpath all.repo")
                    // let's archive it also so it's easy to see what the final repo file looked like
                    archiveArtifacts 'all.repo'
                }
            }

            pipeutils.stageWithTimeoutWarning('Build Node Image', stage_budgets['Build Node Image']) {
                withCredentials([file(credentialsId: 'oscontainer-push-registry-secret', variable: 'REGISTRY_AUTH_FILE')]) {
                     def build_from = params.FROM ?: stream_info.from
                     def extra_build_args = []
                     if (unique_tag != "") {
                         extra_build_args += ["--label", "coreos.build.manifest-list-tag=${unique_tag}"]
                     }
                     // for now this is opt-in, but once it propagates we can flip
                     // it to opt-out (or just unconditional)
                     if (stream_info.get('build_args_file')) {
                         def baf = (stream_info.get('build_args_file') == true) ? build_args_file : stream_info.get('build_args_file')
                         extra_build_args += ["--build-arg-file", "${baf}"]
                     } else {
                         // In the non build_args_file case the stream class
                         // label needs to be set manually here.
                         extra_build_args += ["--label", "${stream_class_label}"]
                     }
                     if (stream_info.get('container_file')) {
                         extra_build_args  += ["--git-containerfile", "${stream_info.get('container_file')}"]
                     }

                     node_image_manifest_digest = pipeutils.build_and_push_image(arches: arches,
                                                    src_commit: commit,
                                                    src_url: src_config_url,
                                                    staging_repository: registry_staging_repo,
                                                    image_tag_staging: registry_staging_tag,
                                                    manifest_tag_staging: "${registry_staging_tag}",
                                                    // notsecret (for secret scanners)
                                                    secret: (yumrepos_file ? "id=yumrepos,src=${yumrepos_file}" : ""),
                                                    from: build_from,
                                                    v2s2: v2s2,
                                                    extra_build_args: ["--security-opt label=disable", "--mount-host-ca-certs", "--force",
                                                                       "--add-openshift-build-labels"] + extra_build_args)
                }
            }

            if (stream_info.extensions != false) {
                pipeutils.stageWithTimeoutWarning('Build Extensions Image', stage_budgets['Build Extensions Image']) {
                    withCredentials([file(credentialsId: 'oscontainer-push-registry-secret', variable: 'REGISTRY_AUTH_FILE')]) {
                        // Use the node image as from
                        def build_from = "${registry_staging_repo}@${node_image_manifest_digest}"
                        def extra_build_args = []
                        if (unique_tag != "") {
                            extra_build_args += ["--label", "coreos.build.manifest-list-tag=${unique_tag}-extensions"]
                        }
                        // for now this is opt-in, but once it propagates we can flip
                        // it to opt-out (or just unconditional)
                        if (stream_info.get('build_args_file')) {
                            def baf = (stream_info.get('build_args_file') == true) ? build_args_file : stream_info.get('build_args_file')
                            extra_build_args += ["--build-arg-file", "${baf}"]
                        } else {
                            // In the non build_args_file case the stream class
                            // label needs to be set manually here.
                            extra_build_args += ["--label", "${stream_class_label}"]
                        }

                        // Check if extensions/Containerfile exists, otherwise fall back to extensions/Dockerfile
                        // for backwards compatibility with older branches.
                        def extensions_containerfile = ""
                        if (stream_info.get('extensions_container_file')) {
                            extensions_containerfile = stream_info.get('extensions_container_file')
                        }
                        else {
                            def raw_url = src_config_url.replace("github.com", "raw.githubusercontent.com")
                            def containerfile_exists = shwrapCapture("curl -sfL ${raw_url}/${commit}/extensions/Containerfile >/dev/null 2>&1 && echo true || echo false").trim() == "true"
                            extensions_containerfile = containerfile_exists ? "extensions/Containerfile" : "extensions/Dockerfile"
                        }
                        extensions_image_manifest_digest = pipeutils.build_and_push_image(arches: arches,
                                                       src_commit: commit,
                                                       src_url: src_config_url,
                                                       staging_repository: registry_staging_repo,
                                                       image_tag_staging: "${registry_staging_tag}-extensions",
                                                       manifest_tag_staging: "${registry_staging_tag}-extensions",
                                                       // notsecret (for secret scanners)
                                                       secret: (yumrepos_file ? "id=yumrepos,src=${yumrepos_file}" : ""),
                                                       from: build_from,
                                                       v2s2: v2s2,
                                                       extra_build_args: ["--security-opt label=disable", "--mount-host-ca-certs",
                                                                          "--git-containerfile", "${extensions_containerfile}", "--force",
                                                                          "--add-openshift-build-labels"] + extra_build_args)
                    }
                }
            }

            // Use the staging repo since we already have the digests
            image_repo = registry_staging_repo
            do_tests()
            do_brew()

            pipeutils.stageWithTimeoutWarning('Release Manifests', stage_budgets['Release Manifests']) {
                withCredentials([file(credentialsId: 'oscontainer-push-registry-secret', variable: 'REGISTRY_AUTH_FILE')]) {
                    // copy the extensions first as the node image existing is a signal
                    // that it's ready for release. So we want all the expected artifacts
                    // to be available when the ART tooling kicks in.

                    // Skopeo does not support pushing multiple tags at the same time
                    // So we just recopy the same image multiple times.
                    // https://github.com/containers/skopeo/issues/513
                    if (stream_info.extensions != false) {
                        for (tag in registry_prod_tags) {
                            pipeutils.copy_image("${registry_staging_repo}@${extensions_image_manifest_digest}",
                                             "${registry_prod_repo}:${tag}-extensions")
                        }
                    }
                    for (tag in registry_prod_tags) {
                        pipeutils.copy_image("${registry_staging_repo}@${node_image_manifest_digest}",
                                         "${registry_prod_repo}:${tag}")
                    }
                }
            }
        } // if (skip_build) ... else
        currentBuild.result = 'SUCCESS'
    } catch (e) {
        currentBuild.result = 'FAILURE'
        throw e
    } finally {
        def message = ":openshift:"
        if (currentBuild.result == 'SUCCESS') {
            currentBuild.description = "${build_description} ⚡"
            message = "${message} :sparkles:"
        } else {
            currentBuild.description = "${build_description} ❌"
            message = "${message} :fire:"
        }

        def node_ref
        def extensions_ref
        def registry_repo
        def unique_tag_display = unique_tag ? "(${unique_tag})" : ""

        if (unique_tag != "") {
            node_ref = ":${unique_tag}"
            extensions_ref = ":${unique_tag}-extensions"
            registry_repo = registry_prod_repo
        } else {
            node_ref = "@${node_image_manifest_digest}"
            extensions_ref = "@${extensions_image_manifest_digest}"
            registry_repo = registry_staging_repo
        }

        def pullspec_links = " <https://${registry_repo}${node_ref}|:node:>"
        if (extensions_image_manifest_digest) {
            pullspec_links += " <https://${registry_repo}${extensions_ref}|:puzzle-piece:>"
        }

        message = "${message} build-node-image #${env.BUILD_NUMBER} <${env.BUILD_URL}|:jenkins:> <${env.RUN_DISPLAY_URL}|:ocean:> ${build_description}${unique_tag_display} ${pullspec_links}"
        pipeutils.trySlackSend(message: message)
    }
}}} // cosaPod, timeout (global_timeout_mins hard), and lock finish here
