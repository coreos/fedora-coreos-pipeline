import org.jenkinsci.plugins.credentialsbinding.impl.CredentialNotFoundException
import org.yaml.snakeyaml.Yaml

// Only add pipeline-specific things here. Otherwise add to coreos-ci-lib
// instead.

// map of Jenkins URL to (S3 bucket, S3 bucket builds key, hotfix allowed)
PROTECTED_JENKINSES = [
    'https://jenkins-fedora-coreos-pipeline.apps.ocp.fedoraproject.org/':
        ['fcos-builds', 'prod/streams/${STREAM}', false],
    'https://jenkins-rhcos--devel-pipeline.apps.int.preprod-stable-spoke1-dc-iad2.itup.redhat.com/':
        ['rhcos-ci', 'prod/streams/${STREAM}', true],
    'https://jenkins-rhcos.apps.ocp-virt.prod.psi.redhat.com/':
        ['art-rhcos-ci', 'prod/streams/${STREAM}', true],
    'https://jenkins-rhcos--prod-pipeline.apps.int.prod-stable-spoke1-dc-iad2.itup.redhat.com/':
        ['art-rhcos-ci', 'prod/streams/${STREAM}', true]
]

def load_jenkins_config() {
    return readJSON(text: shwrapCapture("""
        oc get configmap -o json jenkins-config | jq .data
    """))
}

def load_pipecfg(hotfix_url = "", hotfix_ref = "") {
    def jenkinscfg = load_jenkins_config()
    def url = hotfix_url ?: jenkinscfg['pipecfg-url']
    def ref = hotfix_ref ?: jenkinscfg['pipecfg-ref']

    def pipecfg
    if (url == 'in-tree') {
        pipecfg = readYaml(file: "config.yaml")
    } else {
        // this uses the `checkout` workflow step instead of just manually cloning so
        // that changes show up in the Jenkins UI
        checkout([
            $class: 'GitSCM',
            branches: [[name: "origin/${ref}"]],
            extensions: [[$class: 'RelativeTargetDirectory', relativeTargetDir: 'pipecfg']],
            userRemoteConfigs: [[url: url]]
        ])
        pipecfg = readYaml(file: "pipecfg/config.yaml")
    }
    validate_pipecfg(pipecfg, hotfix_url || hotfix_ref)
    return pipecfg
}

def validate_pipecfg(pipecfg, is_hotfix) {
    // Verify that the hotfix override is only used with pipecfgs that define a
    // 'hotfix', and that the canonical pipecfg never has a 'hotfix' section.
    if (is_hotfix && !pipecfg.hotfix) {
        error("Missing 'hotfix' section in pipecfg.")
    } else if (!is_hotfix && pipecfg.hotfix) {
        error("Unexpected 'hotfix' section in pipecfg.")
    }

    if (env.JENKINS_URL in PROTECTED_JENKINSES) {
        // We're running on a protected Jenkins instance. Check the hotfix
        // build policy and that S3 buckets are as expected.
        def (bucket, key, allow_hotfixes) = PROTECTED_JENKINSES[env.JENKINS_URL]
        if (pipecfg.hotfix && !allow_hotfixes) {
            error("Hotfix builds are not allowed on ${env.JENKINS_URL}")
        }
        if (pipecfg.s3 && (bucket != pipecfg.s3.bucket || key != pipecfg.s3.builds_key)) {
            def target_bucket_key = "${pipecfg.s3.bucket}/${pipecfg.s3.builds_key}"
            error("S3 bucket/key on ${env.JENKINS_URL} must be ${bucket}/${key} (found ${target_bucket_key})")
        }
    } else if (AWSBuildUploadCredentialExists()) {
        // We're *not* running on a protected Jenkins instance and we have AWS
        // creds available. Check that we're not trying to push to a protected
        // S3 bucket.

        // Transform PROTECTED_JENKINSES to a map of {bucket -> jenkins URL}
        // for easier lookup and reporting
        def protected_buckets = PROTECTED_JENKINSES.collectEntries{jenkins_url, v ->
            def (bucket, key, allow_hotfixes) = v
            [bucket, jenkins_url]
        }
        if (pipecfg.s3.bucket in protected_buckets) {
            error("S3 bucket ${pipecfg.s3.bucket} can only be used on ${protected_buckets[pipecfg.s3.bucket]}")
        }
    }

    // check that additional arches requested are a subset of what we support
    def unsupported = pipecfg.additional_arches - get_supported_additional_arches()
    if (unsupported) {
        error("Unsupported architectures requested: ${unsupported.join(' ')}")
    }

    // sanity-check hotfix section upfront to not waste time
    if (pipecfg.hotfix) {
        assert pipecfg.hotfix.name : "Hotfix missing 'name' member"
        assert pipecfg.hotfix.name =~ '^[a-zA-Z0-9-_]+$'
    }
}

def load_gc() {
    def jenkinscfg = load_jenkins_config()
    def url = jenkinscfg['pipecfg-url']
    def gc_policy_data
    def filePath = (url == 'in-tree') ? 'gc-policy.yaml' : 'pipecfg/gc-policy.yaml'

    if (fileExists(filePath)) {
        gc_policy_data = readYaml(file: filePath)
    } else {
        echo "GC policy file '${filePath}' not found. Skipping load."
        return null
    }

    return gc_policy_data
}

def add_hotfix_parameters_if_supported() {
    def supported = true
    if (env.JENKINS_URL in PROTECTED_JENKINSES) {
        def (bucket, key, allow_hotfixes) = PROTECTED_JENKINSES[env.JENKINS_URL]
        supported = allow_hotfixes
    }
    if (supported) {
        return [
            string(name: 'PIPECFG_HOTFIX_REPO',
                   description: 'Hotfix repo URL with pipecfg',
                   defaultValue: "",
                   trim: true),
            string(name: 'PIPECFG_HOTFIX_REF',
                   description: 'Hotfix repo ref with pipecfg',
                   defaultValue: "",
                   trim: true),
        ]
    }
    return []
}

def get_source_config_for_stream(pipecfg, stream) {
    def url = pipecfg.source_config.url
    if (pipecfg.streams[stream].source_config_url) {
        url = pipecfg.streams[stream].source_config_url
    }

    def ref = stream
    if (pipecfg.streams[stream].source_config_ref) {
        ref = pipecfg.streams[stream].source_config_ref
    } else if (pipecfg.source_config.ref) {
        ref = utils.substituteStr(pipecfg.source_config.ref, [STREAM: stream])
    }

    return [url, ref]
}

def get_env_vars_for_stream(pipecfg, stream) {
    def x = [:]
    // Grab the globally configured env vars first
    if (pipecfg.env) {
        x.putAll(pipecfg.env)
    }
    // Values in stream specific env vars override
    // the global ones.
    if (pipecfg.streams[stream].env) {
        x.putAll(pipecfg.streams[stream].env)
    }
    return x
}

// Parse and handle the result of Kola
boolean checkKolaSuccess(file) {
    // archive the image if the tests failed
    def report = readJSON(file: "${file}")
    def result = report["result"]
    print("kola result: ${result}")
    if (result != "PASS") {
        return false
    }
    return true
}

// Provides hotfix-aware S3 bucket and prefix for artifact pushing/pulling.
def get_s3_streams_dir(pipecfg, stream) {
    def s = pipecfg.s3.bucket
    if (pipecfg.s3.builds_key) {
        def s3_stream = stream
        if (pipecfg.hotfix) {
            assert pipecfg.s3.builds_key.contains('${STREAM}')
            s3_stream += "-hotfix-${pipecfg.hotfix.name}"
        }
        def key = utils.substituteStr(pipecfg.s3.builds_key, [STREAM: s3_stream])
        s += "/${key}"
    }
    return s
}

def aws_s3_cp_allow_noent(src, dest) {
    // see similar code in `cosa buildfetch`
    shwrapWithAWSBuildUploadCredentials("""
    export AWS_CONFIG_FILE=\${AWS_BUILD_UPLOAD_CONFIG}
    python3 -c '
import os, sys, tempfile, botocore, boto3
src = sys.argv[1]
dest = sys.argv[2]
assert src.startswith("s3://")
bucket, key = src[len("s3://"):].split("/", 1)
s3 = boto3.client("s3")
try:
    with tempfile.NamedTemporaryFile(mode="wb", dir=os.path.dirname(dest), delete=False) as f:
        s3.download_fileobj(bucket, key, f)
        f.flush()
        os.rename(f.name, dest)
    print(f"Downloaded {src} to {dest}")
except botocore.exceptions.ClientError as e:
    if e.response["Error"]["Code"] != "404":
        raise e
    print(f"{src} does not exist")
    ' '${src}' '${dest}'""")
}

def bump_builds_json(stream, buildid, arch, s3_stream_dir, acl) {
    // Bump the remote builds json with the specified build and
    // update the local builds.json. The workflow is:
    //
    // lock
    //      1. download remote builds.json
    //      2. insert build for specified architecture
    //      3. update the local copy
    //      4. upload updated builds.json to the remote
    // unlock
    //
    // XXX: should fold this into `cosa buildupload` somehow
    lock(resource: "builds-json-${stream}") {
        def remotejson = "s3://${s3_stream_dir}/builds/builds.json"
        aws_s3_cp_allow_noent(remotejson, './remote-builds.json')
        shwrap("""
        # If no remote json exists then this is the first run
        # and we'll just upload the local builds.json
        if [ -f ./remote-builds.json ]; then
            TMPD=\$(mktemp -d) && mkdir \$TMPD/builds
            mv ./remote-builds.json \$TMPD/builds/builds.json
            source /usr/lib/coreos-assembler/cmdlib.sh
            insert_build ${buildid} \$TMPD ${arch}
            mkdir -p builds
            cp \$TMPD/builds/builds.json builds/builds.json
        elif [ -n "\${COREOS_ASSEMBLER_REMOTE_SESSION:-}" ]; then
            # If in a remote session then copy the builds.json back local
            mkdir -p ./builds # make local builds directory first
            cosa shell -- cat builds/builds.json > builds/builds.json
        fi
        """)
        shwrapWithAWSBuildUploadCredentials("""
        export AWS_CONFIG_FILE=\${AWS_BUILD_UPLOAD_CONFIG}
        aws s3 cp --cache-control=max-age=300    \
            --acl=${acl} builds/builds.json s3://${s3_stream_dir}/builds/builds.json
        """)
    }
}

// Make a COSA remote session, which is usually used to
// build on a different architecture.
//
// Available parameters:
//    env: (optional) map of key/val pairs of environment variables to set
//    expiration: string that represents a golang duration for how
//                long the container should last (i.e. 4h, 30m)
//    image: string that represents the container image to pull
//    workdir: string that represents the in container working directory
def makeCosaRemoteSession(params = [:]) {
    def expiration = params['expiration']
    def image = params['image']
    def workdir = params['workdir']
    def envArgs = []
    if (params['env']) {
        envArgs = params['env'].collect { k, v -> "--env ${k}=${v}" }
    }
    def session = shwrapCapture("""
    cosa remote-session create --image ${image} \
        ${envArgs.join(" ")} --expiration ${expiration} --workdir ${workdir}
    """)
    return session
}

// Run in a podman remote context on a builder of the given
// architecture.
//
// Available parameters:
//    arch:  string -- The architecture of the desired host
def withPodmanRemoteArchBuilder(params = [:], Closure body) {
    def arch = params['arch']
    if (arch == "x86_64") {
        // k8s secrets don't support undercores in the name so
        // translate it to 'x86-64'
        arch = "x86-64"
    }
    withPodmanRemote(remoteHost: "coreos-${arch}-builder-host",
                     remoteUid:  "coreos-${arch}-builder-uid",
                     sshKey:     "coreos-${arch}-builder-sshkey") {
        body()
    }
}

// Run in a cosa remote session context on a builder of the given
// architecture.
//
// Available parameters:
// session:  string -- The session ID of the already created session
//    arch:  string -- The architecture of the desired host
def withExistingCosaRemoteSession(params = [:], Closure body) {
    def arch = params['arch']
    def session = params['session']
    withPodmanRemoteArchBuilder(arch: arch) {
        withEnv(["COREOS_ASSEMBLER_REMOTE_SESSION=${session}"]) {
            body()
        }
    }
}

// Conditionally run a closure in a remote session (iff it exists).
def withOptionalExistingCosaRemoteSession(params = [:], Closure body) {
    if (params['session'] == "") {
        body()
    } else {
        withExistingCosaRemoteSession(params, body)
    }
}

// Runs closure if credentials exist or not.
def withOptionalRegistryPullCredential(creds, Closure body) {
    try {
        withCredentials(creds) {
            utils.syncCredentialsIfInRemoteSession(['REGISTRY_AUTH_FILE'])
            body()
        }
    } catch (CredentialNotFoundException e) {
        body()
    }
}

// Returns true if the build was triggered by a push notification.
def triggered_by_push() {
    return (currentBuild.getBuildCauses('com.cloudbees.jenkins.GitHubPushCause').size() > 0)
}

// Runs closure if the fedmsg credentials exist, otherwise gracefully return.
def tryWithMessagingCredentials(Closure body) {
    // Here we need to use `dockerCert`, which was renamed to
    // `x509ClientCert` but the binding credentials plugin hasn't
    // been updated to support the new name. https://stackoverflow.com/a/72293992
    tryWithCredentials([file(variable: 'FEDORA_MESSAGING_CONF',
                             credentialsId: 'fedora-messaging-config'),
                        dockerCert(variable: 'FEDORA_MESSAGING_X509_CERT_PATH',
                                   credentialsId: 'fedora-messaging-coreos-x509-cert')]) {
        // Substitute in the full path to the cert/key into the config
        shwrap('''
        sed -i s,FEDORA_MESSAGING_X509_CERT_PATH,${FEDORA_MESSAGING_X509_CERT_PATH}, ${FEDORA_MESSAGING_CONF}
        ''')
        // Also sync it over to the remote if we're operating in a remote session
        utils.syncCredentialsIfInRemoteSession(["FEDORA_MESSAGING_CONF",
                                                "FEDORA_MESSAGING_X509_CERT_PATH"])
        body()
    }
}

// Injects the root CA cert into the cosa pod if available.
def addOptionalRootCA() {
    tryWithCredentials([file(credentialsId: 'additional-root-ca-cert', variable: 'ROOT_CA')]) {
        shwrap('''
            cp $ROOT_CA /etc/pki/ca-trust/source/anchors/
            /usr/lib/coreos-assembler/update-ca-trust-unpriv
        ''')
        // Also sync it over to the remote if we're operating in a remote session
        shwrap('''
        if [ -n "${COREOS_ASSEMBLER_REMOTE_SESSION:-}" ]; then
            # Can't use `cosa remote-session sync` here because we are
            # running on the remote as the unprivileged builder user
            # and not in the root group. But.. we can use `sudo`.
            cat $ROOT_CA | cosa shell -- sudo tee \
                /etc/pki/ca-trust/source/anchors/$(basename $ROOT_CA)
            cosa shell -- sudo /usr/lib/coreos-assembler/update-ca-trust-unpriv
        fi
        ''')
    }
}

// Maps a list of streams to a list of GitSCM branches.
def streams_as_branches(streams) {
    return streams.collect{ [name: "origin/${it}"] }
}

// Retrieves the stream name from a branch name.
def stream_from_branch(branch) {
    assert branch.startsWith('origin/')
    return branch['origin/'.length()..-1]
}

def streams_of_type(config, type) {
    return config.streams.findAll{k, v -> v.type == type}.collect{k, v -> k}
}

def bump_lockfile_streams(config) {
    def global_enabled = config.enable_bump_lockfile ?: false
    return config.streams.findAll{k, v ->
        (v.enable_bump_lockfile != null) ? v.enable_bump_lockfile : global_enabled
    }.collect{k, v -> k}
}

// Returns a list of stream names from `streams_subset` that have `scheduled: true` set
def scheduled_streams(config, streams_subset) {
    return streams_subset.findAll{stream ->
        config.streams[stream].scheduled}.collect{k, v -> k}
}

def get_streams_choices(config, node = null) {
    def stream_source = node ? config.ocp_node_builds.release : config.streams

    def default_stream = stream_source.find { k, v -> v['default'] == true }?.key
    def other_streams = stream_source.keySet().minus(default_stream) as List
    return [default_stream] + other_streams
}

// Returns the default trigger for push notifications. This will trigger builds
// when SCMs change (either the pipeline code itself, or fedora-coreos-config).
def get_push_trigger() {
    return [
        // this corresponds to the "GitHub hook trigger for GITScm polling"
        // checkbox; i.e. trigger a poll when a webhook event comes in at
        // /github-webhook/ for the repo we care about
        githubPush(),
        // but still also force poll SCM every 30m as fallback in case hooks
        // are down/we miss one
        pollSCM('H/30 * * * *')
    ]
}

// Gets desired artifacts to build from pipeline config
def get_artifacts_to_build(pipecfg, stream, basearch, skip_untested) {
    // Explicit stream-level override takes precedence
    def artifacts = (pipecfg.streams[stream].artifacts?."${basearch}" ?: []) as Set
    if (artifacts.isEmpty()) {
        // calculate artifacts from defaults, add additional, remove skip
        artifacts.addAll(pipecfg.default_artifacts.all ?: [])
        artifacts.addAll(pipecfg.default_artifacts."${basearch}" ?: [])
        artifacts.addAll(pipecfg.streams[stream].additional_artifacts?.all ?: [])
        artifacts.addAll(pipecfg.streams[stream].additional_artifacts?."${basearch}" ?: [])
        artifacts.removeAll(pipecfg.streams[stream].skip_artifacts?.all ?: [])
        artifacts.removeAll(pipecfg.streams[stream].skip_artifacts?."${basearch}" ?: [])
    }
    if (skip_untested) {
        // Only build the testable artifacts.
        def testable_artifacts = ["qemu", "metal", "metal4k", "live"]
        for (artifact in artifacts) {
            if (cloud_testing_enabled_for_arch(pipecfg, artifact, basearch)) {
                testable_artifacts += artifact
            }
        }
        artifacts = artifacts.intersect(testable_artifacts)
    }
    return artifacts.toList()
}

// Build all the artifacts requested from the pipeline config for this arch.
def build_artifacts(pipecfg, stream, basearch, skip_untested) {

    // First get the list of artifacts to build from the config
    def artifacts = get_artifacts_to_build(pipecfg, stream, basearch, skip_untested)

    // If `cosa osbuild` is supported then let's build what we can using OSBuild
    if (shwrapRc("cosa shell -- test -e /usr/lib/coreos-assembler/cmd-osbuild") == 0) {
        // Determine which platforms are OSBuild experimental versus
        // stable (i.e. the default is to use OSBuild for them).
        def experimental = shwrapCapture("cosa osbuild --supported-platforms").tokenize()
        def stable = shwrapCapture('''
            cosa shell -- bash -c '
                for buildextend in /usr/lib/coreos-assembler/cmd-buildextend-*; do
                    if [ "$(readlink -f ${buildextend})" == "/usr/lib/coreos-assembler/cmd-osbuild" ]; then
                        # the 42 here chops off /usr/lib/coreos-assembler/cmd-buildextend-
                        echo "${buildextend:42}"
                    fi
                done
            '
        ''').tokenize('\n')
        // Based on the pipeline configuration we'll either use OSBuild for as
        // much as we can (experimental) or just what it is the default for (stable)
        def osbuild_supported_artifacts = stable
        if (pipecfg.streams[stream].osbuild_experimental) {
            osbuild_supported_artifacts = experimental
        }
        // Let's build separately the artifacts that can be built directly with OSBuild.
        def osbuild_artifacts = []
        for (artifact in artifacts) {
            if (artifact in osbuild_supported_artifacts) {
                osbuild_artifacts += artifact
            }
        }
        if (!osbuild_artifacts.isEmpty()) {
            // Remove OSBuild artifacts from the list (including qemu if supported)
            artifacts.removeAll(osbuild_artifacts)
            stage('💽:OSBuild') {
                shwrap("cosa osbuild ${osbuild_artifacts.join(' ')}")
            }
        }
    }

    // Build qemu first if not already built by OSBuild (other artifacts depend on it)
    if (artifacts.contains('qemu')) {
        artifacts.remove('qemu')
        stage('💽:qemu') {
            shwrap("cosa buildextend-qemu")
        }
    }

    // Next let's do some massaging of the inputs based on two problems we
    // need to consider:
    //
    // 1. The `live` build depends on `metal` and `metal4k` artifacts to exist.
    // 2. We can't start too many parallel processes because we bump up into
    //    PID limits in the pipeline. See 24c5265. It also makes it easier to
    //    bump up against memory limits.

    // For 1. we'll sort the artifact list such that `metal` and `metal4k`
    // are at the front of the list and `live` is at the end. We'll also
    // force there to be at least two parallel runs so metal* can finish
    // before live is started..
    def maxRuns
    if (artifacts.contains('live')) {
        artifacts.remove("metal")
        artifacts.remove("metal4k")
        artifacts.remove("live")
        artifacts.add(0, "metal")
        artifacts.add(1, "metal4k")
        artifacts.add("live")

        // Define maxRuns as half of the number of artifacts. We round up here
        // because if dividing by 2 gives us 1.5 then we want to round up to 2
        // because `metal` and `metal4k` both need to go in the first run.
        // Cast to Float here because `staticMethod java.lang.Math round float`
        // is allowed but `staticMethod java.lang.Math round java.math.BigDecimal`
        // gives scriptsecurity.sandbox.RejectedAccessException.
        maxRuns = Math.round(artifacts.size().div(2) as Float) as Integer
    }

    // For 2. we'll run at most 8 tasks in parallel
    if (!maxRuns || maxRuns > 8) {
        maxRuns = 8
    }

    // Define the parallel jobs in a map
    def parallelruns = artifacts.collectEntries {
        ["💽:${it}", { shwrap("cosa buildextend-${it}") }]
    }

    // Execute!
    utils.runParallel(parallelruns, maxRuns)
}

def get_registry_repos(pipecfg, stream, version) {
    def registry_repos = pipecfg.registry_repos ?: [:]
    // get stream-specific bits additional repos
    def additional_repos = pipecfg.streams[stream].additional_registry_repos ?: [:]
    for (repo_id in (additional_repos.keySet() as List)) {
        // merge top-level registry_repos with additional repos
        def merged_registry_repos = registry_repos[repo_id] ?: []
        registry_repos[repo_id] = merged_registry_repos + (additional_repos[repo_id] ?: [])
     }
    for (repo_id in (registry_repos.keySet() as List)) {
        for (repo in registry_repos[repo_id]) {
            if (repo.tags) {
                def processed_tags = []
                for (tag in repo.tags) {
                    tag = utils.substituteStr(tag, [STREAM: stream, VERSION: version])
                    if (pipecfg.hotfix) {
                        // this is a hotfix build; include the hotfix name
                        // in the tag suffix so we don't clobber official
                        // tags
                        tag += "-hotfix-${pipecfg.hotfix.name}"
                    }
                    processed_tags += tag
                }
                repo.tags = processed_tags
            }
        }
    }
    return registry_repos
}

def get_ocp_node_registry_repo(pipecfg, release, timestamp) {
    def staging_repo = pipecfg.ocp_node_builds.registries.staging.image
    def staging_manifest_tags = pipecfg.ocp_node_builds.registries.staging.tags
    def prod_repo = pipecfg.ocp_node_builds.registries.prod.image
    def prod_tags = pipecfg.ocp_node_builds.registries.prod.tags
    def processTags = { tagList ->
        tagList.collect { tag ->
            def substituted = utils.substituteStr(tag, [RELEASE: release, TIMESTAMP: timestamp])
            if (pipecfg.hotfix) {
                // this is a hotfix build; include the hotfix name
                // in the tag suffix so we don't clobber official
                // tags
                substituted += "-hotfix-${pipecfg.hotfix.name}"
            }
            return substituted
        }
    }
    def final_staging_manifest_tags = processTags(staging_manifest_tags)
    def final_prod_tags = processTags(prod_tags)
    return [staging_repo, final_staging_manifest_tags, prod_repo, final_prod_tags]
}

// Determine if the config.yaml has a test_architectures entry for
// this cloud which is intended to limit the architectures that
// are tested for the given cloud.
def cloud_testing_enabled_for_arch(pipecfg, cloud, basearch) {
    if (! utils.credentialsExist([file(variable: 'UNUSED',
                                 credentialsId: "${cloud}-kola-tests-config")])) {
        // If the credential doesn't exist for it then we can't test
        return false
    }
    if (pipecfg.clouds."${cloud}"?.test_architectures) {
        // The list exists. Return true/false if the arch is in the list.
        return basearch in pipecfg.clouds."${cloud}".test_architectures
    } else {
        // If no test_architectures defined for cloud then default
        // to running on all architectures (no limits).
        return true
    }
}


// Runs followup cloud tests based on conditions
def run_cloud_tests(pipecfg, stream, version, cosa, basearch, commit) {
    def testruns = [:]
    // Define a set of parameters that are common to all test.
    def params = [string(name: 'STREAM', value: stream),
                  string(name: 'VERSION', value: version),
                  string(name: 'ARCH', value: basearch),
                  string(name: 'COREOS_ASSEMBLER_IMAGE', value: cosa),
                  string(name: 'SRC_CONFIG_COMMIT', value: commit)]

    // Kick off the Kola AWS job if we have an uploaded image, credentials, and testing is enabled.
    if (cloud_testing_enabled_for_arch(pipecfg, 'aws', basearch) &&
        shwrapCapture("cosa meta --build=${version} --arch=${basearch} --get-value amis") != "None") {
        testruns['Kola:AWS'] = { build job: 'kola-aws', wait: false, parameters: params }
      // XXX: This is failing right now. Disable until the New
      // Year when someone can dig into the problem.
      //testruns['Kola:Kubernetes'] = { build job: 'kola-kubernetes', wait: false, parameters: params }
    }

    // Kick off the Kola Azure job if we have an artifact, credentials, and testing is enabled.
    if (cloud_testing_enabled_for_arch(pipecfg, 'azure', basearch) &&
        shwrapCapture("cosa meta --build=${version} --arch=${basearch} --get-value images.azure") != "None") {
        testruns['Kola:Azure'] = { build job: 'kola-azure', wait: false, parameters: params }
    }

    // Kick off the Kola GCP job if we have an uploaded image, credentials, and testing is enabled.
    if (cloud_testing_enabled_for_arch(pipecfg, 'gcp', basearch) &&
        shwrapCapture("cosa meta --build=${version} --arch=${basearch} --get-value gcp") != "None") {
        testruns['Kola:GCP'] = { build job: 'kola-gcp', wait: false, parameters: params }
    }

    // Kick off the Kola OpenStack job if we have an artifact, credentials, and testing is enabled.
    if (cloud_testing_enabled_for_arch(pipecfg, 'openstack', basearch) &&
        shwrapCapture("cosa meta --build=${version} --arch=${basearch} --get-value images.openstack") != "None") {
        testruns['Kola:OpenStack'] = { build job: 'kola-openstack', wait: false, parameters: params }
    }

    // Now run the kickoff jobs in parallel. These take little time
    // so there isn't much benefit in running them in parallel, but it
    // makes the UI view have less columns, which is useful.
    parallel testruns
}

// Runs followup upgrade tests based on conditions
def run_fcos_upgrade_tests(pipecfg, stream, version, cosa, basearch, commit) {
    def stream_info = pipecfg.streams[stream]

    def min_supported_start_versions = [
        aarch64: 35,
        ppc64le: 38,
        s390x:   36,
        x86_64:  32,
    ]

    // Because of an x86_64 bootloader issue the oldest that is supported
    // on x86_64 is 32.x: https://github.com/coreos/fedora-coreos-tracker/issues/1448
    // All other arches were shipped later than 32 so a min_version of 32 works.
    def min_version = 32 as Integer
    // Use a maximum version that matches the current stream Fedora major version
    // The Fedora major is the first component of the provided version.
    def max_version = version.tokenize('.')[0] as Integer

    // We decided that we won't test all iterations forever so we'll
    // limit testing to the past 10 releases of Fedora.
    // https://github.com/coreos/fedora-coreos-tracker/issues/2146
    def n_minus_ten = max_version - 10
    if (min_version < n_minus_ten) {
        min_version = n_minus_ten
    }

    // A list of all the start versions we want to run tests for
    def start_versions = []

    // If this is a production build we'll run a test from the
    // earliest release of each Fedora major we've supported for this
    // stream. Iterate over the possibilities and kick off a job for
    // each.
    if (stream_info.type == 'production') {
        for (start_version in min_version..max_version) {
            start_versions += start_version
        }
    }

    // If this is a non-production build we'll run a single test from
    // a start version determined by a modulo of the number of builds
    // for this stream. This prevents running the full matrix for each
    // development build, but gradually covers the full matrix over a
    // period of time.
    if (stream_info.type in ['development', 'mechanical']) {
        def builds = readJSON(text: shwrapCapture("cosa shell -- cat builds/builds.json"))
        def offset = builds.builds.size() % (max_version - min_version + 1)
        def start_version = min_version + offset
        start_versions += start_version
    }

    for (start_version in start_versions) {
        // Define a set of parameters that are common to all test.
        def params = [string(name: 'STREAM', value: stream),
                      string(name: 'TARGET_VERSION', value: version),
                      string(name: 'ARCH', value: basearch),
                      string(name: 'COREOS_ASSEMBLER_IMAGE', value: cosa),
                      string(name: 'SRC_CONFIG_COMMIT', value: commit)]
        if (start_version >= min_supported_start_versions[basearch]) {
            params += string(name: 'START_VERSION', value: start_version as String)
            build job: 'kola-upgrade', wait: false, parameters: params
        } else {
            echo "Skipping ${start_version} upgrade test for ${basearch}"
        }
    }
}

// Run closure, ensuring that any xz process started inside will not go over a
// certain memory amount, which is especially useful for pods with hard set
// memory limits.
def withXzMemLimit(limitMi, Closure body) {
    withEnv(["XZ_DEFAULTS=--memlimit=${limitMi}Mi"]) {
        body()
    }
}

def get_cosa_img(pipecfg, stream) {
    // stream-level override takes precedence over top-level
    def cosa_img = pipecfg.streams[stream].cosa_img ?: pipecfg.cosa_img
    // otherwise, default to canonical cosa image
    cosa_img = cosa_img ?: 'quay.io/coreos-assembler/coreos-assembler:main'
    return utils.substituteStr(cosa_img, [STREAM: stream])
}

def get_additional_arches(pipecfg, stream) {
    // stream-level override takes precedence over top-level
    def arches = pipecfg.streams[stream].additional_arches ?: pipecfg.additional_arches
    // apply stream-level skips
    arches -= pipecfg.streams[stream].skip_additional_arches ?: []
    return arches
}

// Run a closure inside a context that has access to the AWS Build
// Upload credentials.
def withAWSBuildUploadCredentials(Closure body) {
    withCredentials([file(variable: 'AWS_BUILD_UPLOAD_CONFIG',
                          credentialsId: 'aws-build-upload-config')]) {
        utils.syncCredentialsIfInRemoteSession(['AWS_BUILD_UPLOAD_CONFIG'])
        body()
    }
}

// Run commands inside a context that has access to the AWS Build
// Upload credentials.
def shwrapWithAWSBuildUploadCredentials(cmds) {
    withAWSBuildUploadCredentials() {
        shwrap(cmds)
    }
}

// Return true or false based on if the AWS Build Upload credential exists
def AWSBuildUploadCredentialExists() {
    def creds = [file(variable: 'AWS_BUILD_UPLOAD_CONFIG',
                      credentialsId: 'aws-build-upload-config')]
    return utils.credentialsExist(creds)
}

// Calls `cosa sign robosignatory --images ...`. Assumes to have access to the
// messaging credentials.
def signImages(stream, version, basearch, s3_stream_dir, verify_only=false) {
    def verify_arg = verify_only ? "--verify-only" : ""
    shwrapWithAWSBuildUploadCredentials("""
    cosa sign --build=${version} --arch=${basearch} \
        robosignatory --s3 ${s3_stream_dir}/builds \
        --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG} \
        --extra-fedmsg-keys stream=${stream} \
        --images ${verify_arg} \
        --fedmsg-conf \${FEDORA_MESSAGING_CONF}
    """)
}

// Grabs the jenkins.io/emoji-prefix annotation from the slack-api-token
def getSlackEmojiPrefix() {
    def emoji = shwrapCapture("""
        oc get secret -o json slack-api-token | \
          jq -r '.metadata.annotations["jenkins.io/emoji-prefix"]'
    """)
    return emoji == 'null' ? "" : emoji
}

// Emits Slack message if set up, otherwise does nothing.
def trySlackSend(params) {
    if (utils.credentialsExist([string(credentialsId: 'slack-api-token', variable: 'UNUSED')])) {
        // If not given a color, determine what color the message should
        // be based on the current build results.
        if (!params.color) {
            switch(currentBuild.result) {
                case 'SUCCESS':
                    params.color = 'good';
                    break;
                case 'UNSTABLE':
                    params.color = 'warning';
                    break;
                default:
                    params.color = 'danger';
                    break;
            }
        }
        // Prefix all slack messages with the emoji in the jenkins.io/emoji-prefix
        // annotation on the slack-api-token secret. If it doesn't exist then
        // default to just a generic CoreOS emoji.
        def emoji = getSlackEmojiPrefix() ?: ':coreos:'
        params.message = "${emoji} ${params.message}"
        slackSend(params)
    }
}

// Returns the set of architectures that this Jenkins instance has support for.
def get_supported_additional_arches() {
    def known_additional_arches = ["aarch64", "s390x", "ppc64le"]
    def supported = []
    for (arch in known_additional_arches) {
        if (utils.credentialsExist([string(credentialsId: "coreos-${arch}-builder-host",
                                           variable: 'UNUSED')])) {
            supported += arch
        }
    }
    return supported
}

// try sending a message on matrix through maubot
def matrixSend(message) {

    withCredentials([usernamePassword(credentialsId: 'matrix-bot-webhook-token',
                                      usernameVariable: 'MATRIX_WEBHOOK_URL',
                                      passwordVariable: 'TOKEN')]) {

    shwrap("""
           curl -X POST -H "Content-Type: application/json" \
           -u \$TOKEN \$MATRIX_WEBHOOK_URL \
           --silent \
           -d '
           {
             "body": "$message"
            }'
    """)
    }
}

def build_remote_image(arches, commit, url, repo, tag, secret=None, from=None,
                        extra_build_args = []) {
    def build_args = ["--git-ref", commit, "--git-url", url, "--repo", repo,
                      "--push-to-registry"]
    if (secret) {
         build_args += ["--secret", secret]
    }
    if (from) {
        build_args += ["--from", from]
    }
    build_args += extra_build_args
    parallel arches.collectEntries { arch ->
        [arch, {
            pipeutils.withPodmanRemoteArchBuilder(arch: arch) {
                def final_args = build_args + ["--arch", arch, "--tag", "${tag}-${arch}"]
                final_args += ["--write-digest-to-file", "${tag}-${arch}"]
                shwrap("cosa remote-build-container ${final_args.join(' ')}")
            }
        }]
    }
    // Read digest files sequentially after parallel completes to
    // avoid a race condition with concurrent list append.
    def digest_list = []
    for (arch in arches) {
        def digest = readFile("${tag}-${arch}").trim()
        if (!digest) {
            error("Empty or missing digest for arch ${arch} from file ${tag}-${arch}")
        }
        digest_list += digest
        shwrap("rm -f ${tag}-${arch}")
    }
    return digest_list
}

def push_manifest(digests, repo, manifest_tag, v2s2) {
    if (!digests) {
        error("No digests provided to push_manifest")
    }
    def images = ""
    for (digest in digests) {
        if (!digest?.trim()) {
            error("Empty digest found in push_manifest digest list")
        }
        images += " --image=docker://${repo}@${digest}"
    }
    def digest = ""
    def digest_file = "${manifest_tag}.digestfile"
    // save the digest to a file named after the tag we are pushing
    def push_args = ["--write-digest-to-file", digest_file]
    if (v2s2) {
        push_args += ["--v2s2"]
    }
    // arbitrarily selecting the s390x builder; we don't run this
    // locally because podman wants user namespacing (yes, even just
    // to push a manifest...)
    pipeutils.withPodmanRemoteArchBuilder(arch: "s390x") {
        // Retry to handle transient registry failures (e.g., HTTP 500/503)
        retry(3) {
            try {
                shwrap("""
                cosa push-container-manifest \
                    --tag ${manifest_tag} --repo ${repo} ${images} ${push_args.join(' ')}
                """)
            } catch (e) {
                sleep 10
                throw e
            }
        }
    }
    digest = readFile(digest_file)
    shwrap("rm ${digest_file}")
    return digest
}

def copy_image(src_image, dest_image, authfile = "") {
    if (authfile != "") {
        authfile = "--authfile=${authfile}"
    }
    shwrap("""
        skopeo copy --preserve-digests --retry-times 5 --all ${authfile} \
            docker://${src_image} \
            docker://${dest_image}
    """)
}

def delete_tags(digests, repo, manifest_tag, authfile = "") {
    if (authfile != "") {
        authfile = "--authfile=${authfile}"
    }
    shwrap("""
        export STORAGE_DRIVER=vfs # https://github.com/coreos/fedora-coreos-pipeline/issues/723#issuecomment-1297668507
        skopeo delete ${authfile} docker://${repo}:${manifest_tag}
    """)
    parallel digests.keySet().collectEntries{arch -> [digest, {
        shwrap("""
            export STORAGE_DRIVER=vfs # https://github.com/coreos/fedora-coreos-pipeline/issues/723#issuecomment-1297668507
            skopeo delete ${authfile} docker://${repo}:${digest}
        """)
    }]}
}

def get_manifest_digest(image) {
    if (image != '' && !image.contains('@')) {
        shwrap("skopeo inspect --raw -n docker://${image} > manifest.json")
        def digest = shwrapCapture("skopeo manifest-digest manifest.json")
        shwrap("rm -f manifest.json")
        image = "${image.split(':')[0]}@${digest}"
    }
    return image
}

def build_and_push_image(params = [:]) {
// Available parameters:
    // arches:               list    -- List of architectures to run against
    // extra_build_args:     list    -- List of extra commands to pass to `cosa remote` cmd
    // from:                 string  -- Value to replace in the Containerfile
    // image_tag_staging:    string  -- Image tag for the staging repo.
    // manifest_tag_staging: string  -- Manifest tag for the staging repo.
    // secret:               string  -- File path for the `podman --secret`
    // src_commit:           string  -- Source Git commit.
    // src_url:              string  -- Source Git URL.
    // staging_repository:   string  -- Repository URL for the staging repo.
    // v2s2:                 bool    -- Use docker v2s2 format rather than OCI. Default to false.

    def secret = params.get('secret', "");
    def from = params.get('from', "");
    def manifest_digest = ""
    def extra_build_args = params.get('extra_build_args', "");
    def v2s2 = params.get('v2s2', false);

    from = get_manifest_digest(from)
    def digests = build_remote_image(params['arches'], params['src_commit'], params['src_url'], params['staging_repository'],
                                     params['image_tag_staging'], secret, from, extra_build_args)
    stage("Push Manifest") {
        manifest_digest = push_manifest(digests, params['staging_repository'], params['manifest_tag_staging'], v2s2)
    }
    return manifest_digest
}

def get_arch_image_digest(from) {
    return readJSON(text: shwrapCapture("""
        skopeo inspect --raw docker://${from} | \
            jq -r '.manifests | map({(.platform.architecture): .digest}) | add'
    """))
}

def brew_upload(arches, release, repo, manifest_digest, extensions_manifest_digest, version, pipecfg) {
    def node_digest_arch_map = get_arch_image_digest("${repo}@${manifest_digest}")
    def extensions_node_digest_arch_map  = get_arch_image_digest("${repo}@${extensions_manifest_digest}")
    for (arch in arches) {
        def inspect_arch = rpm_to_go_arch(arch)
        def node_image = "${repo}@${node_digest_arch_map[inspect_arch]}"
        def extensions_node_image = "${repo}@${extensions_node_digest_arch_map[inspect_arch]}"

        // Get metadata files with package information
        shwrap("""oc image extract $node_image[-1] --file /usr/share/openshift/base/meta.json
                  oc image extract $extensions_node_image[-1] --file usr/share/rpm-ostree/extensions.json
        """)
        shwrap("""
            coreos-assembler koji-upload \
                upload --reserve-id \
                --keytab "/run/kubernetes/secrets/brew-keytab/brew.keytab" \
                --build $release-${version} \
                --retry-attempts 6 \
                --buildroot . \
                --owner ${pipecfg.brew.principal} \
                --profile ${pipecfg.brew.profile} \
                --tag ${pipecfg.ocp_node_builds.release[release].brew_tag} \
                --arch ${arch} \
                --node-image
        """)
    }
}

// maps RPM-style architecture names to Go-style architecture names
// used by skopeo and container manifests.
def rpm_to_go_arch(arch) {
    def archAliasMap = [
        "x86_64"  : "amd64",
        "aarch64" : "arm64",
        "s390x"   : "s390x",
        "ppc64le" : "ppc64le"
    ]
    return archAliasMap[arch]
}

// Defines some sort of loose policy around skipping build of untested
// artifacts in our mechanical/development streams.
// https://github.com/coreos/fedora-coreos-pipeline/issues/1189
def should_we_skip_untested_artifacts(pipecfg) {
    // Only perform skipping if the pipecfg knob is set and we're
    // not operating on a production stream.
    if (pipecfg.misc?.allow_skip_of_untested_artifacts &&
        pipecfg.streams[params.STREAM].type != "production") {
        // Ok. This pipeline allows skipping, but do we want to?
        // Currently we skip on all but one day a week. The once a
        // week at least gives us some testing/pulse of being able
        // to build the artifacts we typically skip.
        def calendar = java.util.Calendar.getInstance()
        def dayOfWeek = calendar.get(java.util.Calendar.DAY_OF_WEEK)

        // Calendar.DAY_OF_WEEK is 1 (Sunday) through 7 (Saturday).
        // We need a map to convert the number to the full day name string.
        def days = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"]
        def today = days[dayOfWeek - 1] // Subtract 1 for 0-based array index
        return today != "Friday"
    } else {
        return false
    }
}

// Run a stage with a soft timeout warning. If the stage takes longer
// than budgetMins, a warning is emitted to the console log and the
// build is marked UNSTABLE, but the stage is NOT aborted. Only the
// caller's outer hard timeout can abort execution.
//
// Usage:
//   pipeutils.stageWithTimeoutWarning('Build Node Image', 25) {
//       // ... stage body ...
//   }
def stageWithTimeoutWarning(String name, int budgetMins, Closure body) {
    def start = System.currentTimeMillis()
    stage(name) {
        body()
    }
    def elapsedMins = (System.currentTimeMillis() - start) / 60000.0
    if (elapsedMins > budgetMins) {
        echo "WARNING: stage '${name}' took ${String.format('%.1f', elapsedMins)}m " +
             "(soft budget: ${budgetMins}m)"
        if (currentBuild.result == null || currentBuild.result == 'SUCCESS') {
            currentBuild.result = 'UNSTABLE'
        }
    }
}

// Prepare image access configuration, optionally through a proxy.
//
// Parameters:
//   image:             string -- The container image URL
//   proxy_domain:      string -- (optional) Proxy domain to use instead of quay.io
//   auth_user:         string -- Username for authentication
//   auth_password:     string -- Password for authentication
//   auth_file_path:    string -- (optional) Path for auth file, defaults to /tmp/auth.json
//
// Returns a map with:
//   - image:         the image URL (modified if proxy is used)
//   - auth_file:     the auth file path (or empty string)
//   - auth_file_arg: the --authfile argument for skopeo (or empty string)
//   - login_cmd:     the skopeo login command (or ":" for noop)
def getImageAccessConfig(Map params) {
    def image = params.image
    def proxy_domain = params.proxy_domain
    def auth_user = params.auth_user
    def auth_password = params.auth_password
    def auth_file_path = params.get('auth_file_path', '/tmp/auth.json')

    def result = [
        image: image,
        auth_file: "",
        auth_file_arg: "",
        login_cmd: ":"
    ]

    // Only apply proxy for Konflux internal registry
    if (proxy_domain && image.contains("quay.io/redhat-user-workloads/")) {
        result.image = image.replace("quay.io", proxy_domain)
        result.auth_file = auth_file_path
        result.auth_file_arg = "--authfile ${auth_file_path}"
        result.login_cmd = "skopeo login ${result.auth_file_arg} -u ${auth_user} -p \${${auth_password}} ${proxy_domain} >/dev/null"
    }

    return result
}

// Import a Konflux-built OCI container image using cosa import.
//
// This function handles authentication to the Konflux registry (via proxy
// if configured) and imports the container image into the cosa build.
//
// Parameters:
//   oci_image:       string -- The Konflux OCI image URL to import
//   konflux_config:  map -- Konflux configuration (proxy_domain, token_credential)
//   parent_arg:      string -- Parent build argument for cosa import (e.g., "--parent-build X.Y.Z")
//   stream:          string -- Expected stream name for validation
//
// Returns a map with:
//   - buildid:       the build ID from the imported image
//   - build_meta:    the full build metadata
def import_konflux_oci_image(Map params) {
    def oci_image = params.oci_image
    def konflux_config = params.konflux_config ?: [:]
    def parent_arg = params.get('parent_arg', '')
    def stream = params.stream

    echo "Importing Konflux OCI image: ${oci_image}"

    // Use getImageAccessConfig to handle proxy authentication if needed
    def access_config = getImageAccessConfig(
        image: oci_image,
        proxy_domain: konflux_config.proxy_domain,
        auth_user: konflux_config.token_credential,
        auth_password: 'KONFLUX_API_TOKEN'
    )

    withCredentials([string(credentialsId: konflux_config.token_credential, variable: 'KONFLUX_API_TOKEN')]) {
        shwrap("""
        cosa shell -- env KONFLUX_API_TOKEN=\${KONFLUX_API_TOKEN} bash -c '${access_config.login_cmd} && REGISTRY_AUTH_FILE=${access_config.auth_file} cosa import docker://${access_config.image} --skip-prune ${parent_arg}'
        """)
    }

    def build_meta = readJSON(text: shwrapCapture("cosa meta --dump"))
    def oci_stream = build_meta['coreos-assembler.oci-imported-labels']['com.coreos.stream'] ?: ''
    if (stream != oci_stream) {
        error("STREAM parameter value '${stream}' does not match the one from the OCI image '${oci_stream}'")
    }

    return [
        buildid: build_meta.buildid,
        build_meta: build_meta
    ]
}

// Permanent KUBECONFIG file for Konflux operations
KONFLUX_KUBECONFIG = "/tmp/konflux-kubeconfig"

// Validate Konflux configuration for a stream.
// Throws an error if required configuration is missing.
// Returns the konflux config map for convenience.
//
// Parameters:
//   pipecfg:     map -- Pipeline configuration
//   stream_info: map -- Stream-specific configuration
//   stream:      string -- Stream name (for error messages)
def validate_konflux_config(pipecfg, stream_info, stream) {
    def konflux = pipecfg.konflux ?: [:]
    def required_konflux_config = [
        "api_url",
        "kubearchive_url",
        "namespace",
        "token_credential",
    ]
    def missing_konflux_config = required_konflux_config.findAll { !konflux.get(it) }
    if (!stream_info.konflux_application) {
        missing_konflux_config += "konflux_application"
    }
    if (missing_konflux_config) {
        error("Missing Konflux configuration for ${stream}: ${missing_konflux_config.join(', ')}")
    }
    return konflux
}

// Ensure we are logged into the Konflux cluster.
// Uses a permanent KUBECONFIG file and only logs in if not already authenticated.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, namespace, token_credential)
def ensure_konflux_login(konflux_config) {
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KONFLUX_API_URL=${konflux_config.api_url}",
    ]) {
        withCredentials([string(credentialsId: konflux_config.token_credential,
                                variable: 'KONFLUX_API_TOKEN')]) {
            shwrap('''
                # Check if already logged in to the correct server
                if oc whoami --show-server 2>/dev/null | grep -q "${KONFLUX_API_URL}"; then
                    echo "Already logged in to Konflux"
                else
                    echo "Logging in to Konflux..."
                    oc login \
                        --server="${KONFLUX_API_URL}" \
                        --token="${KONFLUX_API_TOKEN}" \
                        >/dev/null
                fi
            ''')
        }
    }
}

// Get the validated Konflux Snapshot to import for a component.
//
// Reuse the latest one built from a push to the source config branch,
// unless a newer build is in progress, in which case wait for it. Trigger
// a build of the branch HEAD if `force` is set, if there is no Snapshot
// yet, or if the latest build failed. In the latter case, rebuilding the
// HEAD is equivalent to retrying the failed build: had any later commit
// touched files relevant to the component, it would have triggered a newer
// on-push build, so the component's files are identical in both commits.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, kubearchive_url, namespace, token_credential)
//   component_name:  string -- Name of the Konflux component
//   branch:          string -- Source config branch name
//   head_commit:     string -- Source config branch HEAD commit SHA
//   force:           boolean -- Always trigger a build of the HEAD (optional)
//
// Returns a map with:
//   - name:            string -- Snapshot name
//   - container_image: string -- Container image URL with digest
//   - commit_sha:      string -- Source commit SHA
def get_konflux_snapshot(Map params) {
    def konflux_config = params.konflux_config
    def component_name = params.component_name
    def branch = params.branch
    def head_commit = params.head_commit

    if (params.force) {
        echo "FORCE is set: triggering a Konflux build of ${head_commit}"
        return trigger_and_wait_for_konflux_build(
            konflux_config: konflux_config,
            component_name: component_name,
            commit_sha: head_commit
        )
    }

    def ref_snapshot = find_latest_validated_push_snapshot(
        konflux_config: konflux_config,
        component_name: component_name,
        branch: branch
    )
    if (!ref_snapshot.found) {
        echo "No validated Konflux snapshot yet: triggering a Konflux build of ${head_commit}"
        return trigger_and_wait_for_konflux_build(
            konflux_config: konflux_config,
            component_name: component_name,
            commit_sha: head_commit
        )
    }

    def latest_run = find_latest_push_pipelinerun(
        konflux_config: konflux_config,
        component_name: component_name,
        branch: branch,
        since: ref_snapshot.timestamp,
        exclude: ref_snapshot.build_pipelinerun
    )
    if (!latest_run.found) {
        echo "No Konflux build since snapshot ${ref_snapshot.name}: reusing it"
        return ref_snapshot
    }
    if (latest_run.status == "Failed") {
        echo "Latest Konflux build ${latest_run.name} of ${latest_run.commit_sha} failed: triggering a Konflux build of ${head_commit}"
        return trigger_and_wait_for_konflux_build(
            konflux_config: konflux_config,
            component_name: component_name,
            commit_sha: head_commit
        )
    }
    echo "Waiting for latest Konflux build ${latest_run.name} of ${latest_run.commit_sha}"
    return wait_for_konflux_pipelinerun(
        konflux_config: konflux_config,
        component_name: component_name,
        pipelinerun_name: latest_run.name
    )
}

// Trigger a Konflux build of a component and wait for its Snapshot.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, namespace, token_credential)
//   component_name:  string -- Name of the Konflux component
//   commit_sha:      string -- Source commit SHA expected to be built
//
// Returns the map returned by `wait_for_konflux_pipelinerun()`.
def trigger_and_wait_for_konflux_build(Map params) {
    def trigger_result = trigger_konflux_build(params.konflux_config, params.component_name)
    return wait_for_konflux_pipelinerun(
        konflux_config: params.konflux_config,
        component_name: params.component_name,
        trigger_time: trigger_result.trigger_time,
        commit_sha: params.commit_sha
    )
}

// Find the latest validated Konflux Snapshot built from a push to the
// source config branch.
//
// On-push PipelineRuns are triggered by Pipelines as Code only when a push
// touches files relevant to the component, so the latest validated Snapshot
// from a push (or from a manual `incoming` trigger) reflects the latest
// relevant source config content for the component.
//
// Several branches may build the same component (e.g. during stream branching
// preparation). The `branch` parameter ensures we only consider Snapshots
// targeting the right branch, so that the pipecfg remains the source of truth:
// builds from the new branch are only picked up once `source_config_ref` is
// updated to point to it.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, kubearchive_url, namespace, token_credential)
//   component_name:  string -- Name of the Konflux component
//   branch:          string -- Source config branch name
//
// Returns a map with:
//   - found:             boolean -- true if a validated snapshot exists
//   - name:              string -- Snapshot name (if found)
//   - container_image:   string -- Container image URL with digest (if found)
//   - commit_sha:        string -- Source commit SHA (if found)
//   - build_pipelinerun: string -- Name of the PipelineRun which built it (if found)
//   - timestamp:         string -- ISO creation timestamp of the build PipelineRun
//                                  if it is still in the cluster or in KubeArchive,
//                                  or else of the Snapshot (if found)
def find_latest_validated_push_snapshot(Map params) {
    def konflux_config = params.konflux_config
    def component_name = params.component_name
    def branch = params.branch

    ensure_konflux_login(konflux_config)

    def result
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KUBECTL_PLUGIN_KA_HOST=${konflux_config.kubearchive_url}",
        "KONFLUX_NAMESPACE=${konflux_config.namespace}",
        "KONFLUX_COMPONENT=${component_name}",
        "KONFLUX_BRANCH=${branch}",
    ]) {
        def snapshot_json = shwrapCapture('''
            oc get snapshots \
                --namespace="${KONFLUX_NAMESPACE}" \
                --selector="appstudio.openshift.io/component=${KONFLUX_COMPONENT},pac.test.appstudio.openshift.io/event-type in (push,incoming)" \
                --output=json | \
            jq -ec --arg component "${KONFLUX_COMPONENT}" --arg branch "${KONFLUX_BRANCH}" '
                # Filter for validated snapshots (AppStudioTestSucceeded: True)
                # targeting the source config branch
                [.items[] | select(
                    .metadata.annotations["build.appstudio.redhat.com/target_branch"] == $branch and
                    .status.conditions != null and
                    any(.status.conditions[]; .type == "AppStudioTestSucceeded" and .status == "True")
                )]
                | sort_by(.metadata.creationTimestamp)
                | last
                | if . == null then
                    {found: false}
                  else
                    {
                      found: true,
                      name: .metadata.name,
                      commit_sha: .metadata.annotations["build.appstudio.redhat.com/commit_sha"],
                      container_image: (
                        .spec.components[]
                        | select(.name == $component)
                        | .containerImage
                      ),
                      build_pipelinerun: (.metadata.labels["appstudio.openshift.io/build-pipelinerun"] // ""),
                      timestamp: .metadata.creationTimestamp
                    }
                  end
            '
        ''')
        result = readJSON(text: snapshot_json)

        if (result.found && result.build_pipelinerun) {
            // Prefer the creation time of the build PipelineRun so that we
            // don't miss PipelineRuns created while it was running. It is
            // pruned from the cluster shortly after it completes, so look
            // it up in KubeArchive too.
            def pipelinerun_created = shwrapCapture("""
                oc ka get pipelineruns ${result.build_pipelinerun} \
                    --namespace="\${KONFLUX_NAMESPACE}" \
                    --output=json 2>/dev/null | \
                jq -er '.items[0].metadata.creationTimestamp' 2>/dev/null || true
            """)
            if (pipelinerun_created) {
                result.timestamp = pipelinerun_created
            }
        }
    }

    if (result.found) {
        echo "Found latest validated Konflux snapshot: ${result.name} for commit ${result.commit_sha} on branch ${branch}"
    } else {
        echo "No validated Konflux snapshot found for component ${component_name} on branch ${branch}"
    }

    return result
}

// Find the most recent push or incoming build PipelineRun of a Konflux
// component created after a given time.
//
// Only the most recent PipelineRun matters: it builds a source config
// content which includes all the changes of the previous ones.
//
// PipelineRuns are pruned from the cluster shortly after they complete, so
// they are looked up in KubeArchive too. Otherwise, a PipelineRun which
// failed without producing a Snapshot would go unnoticed.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, kubearchive_url, namespace, token_credential)
//   component_name:  string -- Name of the Konflux component
//   branch:          string -- Source config branch name
//   since:           string -- ISO timestamp; only PipelineRuns created after it are considered
//   exclude:         string -- Name of a PipelineRun to ignore (optional)
//
// Returns a map with:
//   - found:       boolean -- true if such a PipelineRun exists
//   - name:        string -- PipelineRun name (if found)
//   - commit_sha:  string -- Source commit SHA (if found)
//   - status:      string -- one of "Pending", "Running", "Succeeded" or "Failed"
//                            (if found). A PipelineRun which succeeded but whose
//                            Snapshot failed validation is reported as "Failed",
//                            and one whose Snapshot is not validated yet as "Running".
def find_latest_push_pipelinerun(Map params) {
    def konflux_config = params.konflux_config
    def component_name = params.component_name
    def branch = params.branch
    def since = params.since
    def exclude = params.exclude ?: ""

    ensure_konflux_login(konflux_config)

    def result
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KUBECTL_PLUGIN_KA_HOST=${konflux_config.kubearchive_url}",
        "KONFLUX_NAMESPACE=${konflux_config.namespace}",
        "KONFLUX_COMPONENT=${component_name}",
        "KONFLUX_BRANCH=${branch}",
        "SINCE=${since}",
        "EXCLUDE=${exclude}",
    ]) {
        def pipelinerun_json = shwrapCapture('''
            if ! pipelineruns=$(oc ka get pipelineruns \
                    --namespace="${KONFLUX_NAMESPACE}" \
                    --selector="appstudio.openshift.io/component=${KONFLUX_COMPONENT},pipelines.appstudio.openshift.io/type=build,pipelinesascode.tekton.dev/event-type in (push,incoming)" \
                    --after="${SINCE}" \
                    --limit=0 \
                    --output=json); then
                # `oc ka get` fails when nothing matches, and prints its
                # errors on stdout
                case "${pipelineruns}" in
                    *"no resources found"*) pipelineruns='{"items": []}' ;;
                    *) echo "${pipelineruns}" >&2; exit 1 ;;
                esac
            fi
            echo "${pipelineruns}" | \
            jq -ec --arg since "${SINCE}" --arg exclude "${EXCLUDE}" --arg branch "${KONFLUX_BRANCH}" '
                # `--after` only filters the archived PipelineRuns
                [.items[] | select(
                    .metadata.annotations["build.appstudio.redhat.com/target_branch"] == $branch and
                    .metadata.creationTimestamp > $since and
                    .metadata.name != $exclude
                )]
                | sort_by(.metadata.creationTimestamp)
                | last
                | if . == null then
                    {found: false}
                  else
                    {
                      found: true,
                      name: .metadata.name,
                      commit_sha: .metadata.labels["pipelinesascode.tekton.dev/sha"],
                      status: (
                        if .status.conditions == null then "Running"
                        elif any(.status.conditions[]; .type == "Succeeded" and .status == "True") then "Succeeded"
                        elif any(.status.conditions[]; .type == "Succeeded" and .status == "False") then "Failed"
                        elif any(.status.conditions[]; .type == "Succeeded" and .status == "Unknown" and .reason == "PipelineRunPending") then "Pending"
                        else "Running"
                        end
                      )
                    }
                  end
            '
        ''')
        result = readJSON(text: pipelinerun_json)

        if (result.found && result.status == "Succeeded") {
            def snapshot_status = shwrapCapture("""
                oc get snapshots \
                    --namespace="\${KONFLUX_NAMESPACE}" \
                    --selector="appstudio.openshift.io/build-pipelinerun=${result.name}" \
                    --output=json | \\
                jq -er '
                    .items[0]
                    | if . == null or .status.conditions == null then "Running"
                      elif any(.status.conditions[]; .type == "AppStudioTestSucceeded" and .status == "True") then "Succeeded"
                      elif any(.status.conditions[]; .type == "AppStudioTestSucceeded" and .status == "False") then "Failed"
                      else "Running"
                      end
                '
            """)
            result.status = snapshot_status
        }
    }

    if (result.found) {
        echo "Found latest Konflux build PipelineRun: ${result.name} for commit ${result.commit_sha} on branch ${branch} (status: ${result.status})"
    } else {
        echo "No Konflux build PipelineRun found for component ${component_name} on branch ${branch} since ${since}"
    }

    return result
}

// Trigger a Konflux build by annotating the component.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (api_url, namespace, token_credential)
//   component_name:  string -- Name of the Konflux component to build
//
// Returns a map with:
//   - component:     the component name
//   - trigger_time:  timestamp when the build was triggered (for filtering PipelineRuns)
def trigger_konflux_build(konflux_config, component_name) {
    ensure_konflux_login(konflux_config)

    def trigger_time
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KONFLUX_NAMESPACE=${konflux_config.namespace}",
        "KONFLUX_COMPONENT=${component_name}",
    ]) {
        trigger_time = shwrapCapture('''
            # Get current timestamp before triggering
            date -u +%Y-%m-%dT%H:%M:%SZ

            # Trigger the build
            oc annotate components/${KONFLUX_COMPONENT} \
                --namespace="${KONFLUX_NAMESPACE}" \
                build.appstudio.openshift.io/request=trigger-pac-build \
                --overwrite
        ''').split('\n')[0]
    }
    echo "Triggered Konflux build for component ${component_name} at ${trigger_time}"
    return [
        component: component_name,
        trigger_time: trigger_time
    ]
}

// Wait for a Konflux PipelineRun to complete.
//
// Either track a known PipelineRun by name, or discover the `incoming`
// PipelineRun resulting from `trigger_konflux_build()`.
//
// Parameters:
//   konflux_config:       map -- Konflux configuration (api_url, namespace, token_credential)
//   component_name:       string -- Name of the Konflux component
//   pipelinerun_name:     string -- Name of the PipelineRun to track (optional)
//   trigger_time:         string -- ISO timestamp to filter PipelineRuns created after this time
//                                   (required if pipelinerun_name is not set)
//   commit_sha:           string -- Source commit SHA to filter PipelineRuns
//                                   (required if pipelinerun_name is not set)
//
// Returns a map with:
//   - name:            PipelineRun name
//   - container_image: Container image URL (only on success)
//   - commit_sha:      Source commit SHA (only on success)
def wait_for_konflux_pipelinerun(Map params) {
    def konflux_config = params.konflux_config
    def component_name = params.component_name
    def trigger_time = params.trigger_time
    def commit_sha = params.commit_sha
    def timeout_mins = 240
    def poll_interval_secs = 60

    // Login once before the polling loops
    ensure_konflux_login(konflux_config)

    def start_time = System.currentTimeMillis().intdiv(1000)
    def deadline = start_time + timeout_mins * 60

    // Each polling loop runs in a single shell step which prints the
    // progress, since the Jenkins UI stops displaying the steps of a stage
    // after the first 100.
    def result
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KONFLUX_NAMESPACE=${konflux_config.namespace}",
        "KONFLUX_COMPONENT=${component_name}",
        "TRIGGER_TIME=${trigger_time}",
        "COMMIT_SHA=${commit_sha}",
        "START_TIME=${start_time}",
        "DEADLINE=${deadline}",
        "POLL_INTERVAL=${poll_interval_secs}",
        "PIPELINERUN_NAME=${params.pipelinerun_name ?: ''}",
    ]) {
        // Phase 1: wait for the PipelineRun to be created and to complete
        def pr_json = shwrapCapture('''
            pipelinerun="${PIPELINERUN_NAME:-}"
            if [ -n "${pipelinerun}" ]; then
                echo "Tracking PipelineRun: ${pipelinerun}" >&2
            fi
            while true; do
                if [ -z "${pipelinerun}" ]; then
                    # Since we annotate the component to trigger a build, we do not have
                    # a strict identifier for the resulting PipelineRun. We must query it
                    # using available information and limit the scope as much as possible.
                    # Filter by:
                    #   - component name
                    #   - event-type: incoming (not push or pull-request)
                    #   - type: build (not integration tests)
                    #   - commit SHA
                    #   - created after trigger_time
                    pipelinerun=$(oc get pipelineruns \
                        --namespace="${KONFLUX_NAMESPACE}" \
                        --selector="appstudio.openshift.io/component=${KONFLUX_COMPONENT},pipelinesascode.tekton.dev/event-type=incoming,pipelines.appstudio.openshift.io/type=build,pipelinesascode.tekton.dev/sha=${COMMIT_SHA}" \
                        --sort-by=.metadata.creationTimestamp \
                        --output=json | \
                    jq -er --arg trigger_time "${TRIGGER_TIME}" '
                        [.items[] | select(.metadata.creationTimestamp >= $trigger_time)]
                        | last
                        | .metadata.name // ""
                    ')
                    if [ -n "${pipelinerun}" ]; then
                        echo "Found PipelineRun: ${pipelinerun}" >&2
                    fi
                fi

                status=""
                if [ -n "${pipelinerun}" ]; then
                    pr=$(oc get "pipelinerun/${pipelinerun}" \
                        --namespace="${KONFLUX_NAMESPACE}" \
                        --output=json 2>/dev/null | \
                    jq -ec '
                        {
                            name: .metadata.name,
                            status: (
                                if .status.conditions == null then "Running"
                                elif any(.status.conditions[]; .type == "Succeeded" and .status == "True") then "Succeeded"
                                elif any(.status.conditions[]; .type == "Succeeded" and .status == "False") then "Failed"
                                elif any(.status.conditions[]; .type == "Succeeded" and .status == "Unknown" and .reason == "PipelineRunPending") then "Pending"
                                else "Running"
                                end
                            ),
                            reason: (.status.conditions // [] | map(select(.type == "Succeeded")) | .[0].reason // "Unknown"),
                            message: (.status.conditions // [] | map(select(.type == "Succeeded")) | .[0].message // ""),
                            application: .metadata.labels["appstudio.openshift.io/application"]
                        }
                    ') || pr=$(jq -nc --arg name "${pipelinerun}" '{name: $name, status: "NotFound"}')
                    status=$(jq -r .status <<< "${pr}")
                    case "${status}" in
                        Succeeded|Failed|NotFound)
                            echo "${pr}"
                            exit 0
                            ;;
                    esac
                fi

                if [ "$(date +%s)" -ge "${DEADLINE}" ]; then
                    jq -nc --arg name "${pipelinerun}" '{name: $name, status: "Timeout"}'
                    exit 0
                fi
                elapsed_mins=$(( ($(date +%s) - START_TIME) / 60 ))
                if [ -z "${pipelinerun}" ]; then
                    echo "Waiting for PipelineRun to be created... (${elapsed_mins}m elapsed)" >&2
                elif [ "${status}" = "Pending" ]; then
                    echo "PipelineRun ${pipelinerun} is queued (Konflux is waiting for resources)... (${elapsed_mins}m elapsed)" >&2
                else
                    echo "Waiting for PipelineRun ${pipelinerun} to complete... (${elapsed_mins}m elapsed)" >&2
                fi
                sleep "${POLL_INTERVAL}"
            done
        ''')
        def pr_data = readJSON(text: pr_json)
        def pipelinerun_name = pr_data.name

        if (pr_data.status == "Timeout") {
            report_konflux_failure("Timeout waiting for Konflux Snapshot after ${timeout_mins} minutes")
        } else if (pr_data.status == "Failed") {
            report_konflux_failure(
                "Konflux PipelineRun ${pipelinerun_name} failed: ${pr_data.reason} - ${pr_data.message}",
                describe_failed_konflux_pipelinerun(konflux_config, pr_data.application, pipelinerun_name)
            )
        } else if (pr_data.status == "NotFound") {
            // The PipelineRun may have succeeded and been garbage collected
            echo "PipelineRun ${pipelinerun_name} disappeared, checking for Snapshot..."
        }

        // Phase 2: wait for the Snapshot of the PipelineRun to be created
        // and validated. If the PipelineRun disappeared, its Snapshot must
        // already exist.
        def snapshot_json
        withEnv([
            "PIPELINERUN=${pipelinerun_name}",
            "WAIT_FOR_CREATION=${pr_data.status == 'Succeeded' ? 1 : 0}",
        ]) {
            snapshot_json = shwrapCapture('''
                found=0
                while true; do
                    snapshot=$(oc get snapshots \
                        --namespace="${KONFLUX_NAMESPACE}" \
                        --selector="appstudio.openshift.io/build-pipelinerun=${PIPELINERUN}" \
                        --output=json | \
                    jq -ec --arg component "${KONFLUX_COMPONENT}" '
                        .items[0]
                        | if . == null then
                            {name: "", status: "NotFound"}
                          else
                            {
                              name: .metadata.name,
                              status: (
                                if .status.conditions == null then "Running"
                                elif any(.status.conditions[]; .type == "AppStudioTestSucceeded" and .status == "True") then "Succeeded"
                                elif any(.status.conditions[]; .type == "AppStudioTestSucceeded" and .status == "False") then "Failed"
                                else "Running"
                                end
                              ),
                              reason: (
                                .status.conditions // [] | map(select(.type == "AppStudioTestSucceeded")) | .[0].reason // "Unknown"
                              ),
                              commit_sha: .metadata.annotations["build.appstudio.redhat.com/commit_sha"],
                              container_image: (
                                .spec.components[]
                                | select(.name == $component)
                                | .containerImage
                              ),
                              application: .spec.application
                            }
                          end
                    ')
                    name=$(jq -r .name <<< "${snapshot}")
                    status=$(jq -r .status <<< "${snapshot}")
                    if [ "${status}" != "NotFound" ] && [ "${found}" = 0 ]; then
                        echo "Found Snapshot: ${name}" >&2
                        found=1
                    fi
                    case "${status}" in
                        Succeeded|Failed)
                            echo "${snapshot}"
                            exit 0
                            ;;
                        NotFound)
                            if [ "${WAIT_FOR_CREATION}" != 1 ]; then
                                echo "${snapshot}"
                                exit 0
                            fi
                            ;;
                    esac

                    if [ "$(date +%s)" -ge "${DEADLINE}" ]; then
                        jq -nc --arg name "${name}" '{name: $name, status: "Timeout"}'
                        exit 0
                    fi
                    elapsed_mins=$(( ($(date +%s) - START_TIME) / 60 ))
                    if [ "${status}" = "NotFound" ]; then
                        echo "Waiting for the Snapshot of PipelineRun ${PIPELINERUN} to be created... (${elapsed_mins}m elapsed)" >&2
                    else
                        echo "Waiting for Snapshot ${name}... (${elapsed_mins}m elapsed, status: ${status})" >&2
                    fi
                    sleep "${POLL_INTERVAL}"
                done
            ''')
        }
        def snapshot_data = readJSON(text: snapshot_json)
        def name = snapshot_data.name

        if (snapshot_data.status == "Timeout") {
            report_konflux_failure("Timeout waiting for Konflux Snapshot after ${timeout_mins} minutes")
        } else if (snapshot_data.status == "NotFound") {
            report_konflux_failure("PipelineRun ${pipelinerun_name} disappeared and no Snapshot was found")
        } else if (snapshot_data.status == "Failed") {
            def url = konflux_ui_url(konflux_config, snapshot_data.application, "snapshots/${name}/pipelineruns")
            report_konflux_failure(
                "Konflux Snapshot ${name} failed: ${snapshot_data.reason}",
                url ? "See the integration test PipelineRuns at ${url}" : ""
            )
        }

        echo "Snapshot ${name} completed successfully"
        result = [
            name: snapshot_data.name,
            container_image: snapshot_data.container_image,
            commit_sha: snapshot_data.commit_sha,
            status: snapshot_data.status,
            reason: snapshot_data.reason
        ]
    }
    return result
}

// Report a Konflux failure and abort.
//
// Echo the failure before raising the error so that it shows up as the last
// step of the stage in the Jenkins UI, instead of the last progress message.
//
// Parameters:
//   summary:  string -- One-line description of the failure
//   details:  string -- Additional details to echo (optional)
def report_konflux_failure(summary, details = "") {
    echo(details ? "${summary}\n${details}" : summary)
    error(summary)
}

// Describe the failed TaskRuns of a Konflux PipelineRun, along with a link
// to the PipelineRun in the Konflux UI if `ui_url` is configured.
//
// Must be called while logged into the Konflux cluster.
//
// Parameters:
//   konflux_config:    map -- Konflux configuration (namespace, ui_url)
//   application:       string -- Name of the Konflux application
//   pipelinerun_name:  string -- Name of the PipelineRun
//
// Returns a multi-line string.
def describe_failed_konflux_pipelinerun(konflux_config, application, pipelinerun_name) {
    def failed_tasks = ""
    withEnv([
        "KUBECONFIG=${KONFLUX_KUBECONFIG}",
        "KONFLUX_NAMESPACE=${konflux_config.namespace}",
        "PIPELINERUN=${pipelinerun_name}",
    ]) {
        failed_tasks = shwrapCapture('''
            oc get taskruns \
                --namespace="${KONFLUX_NAMESPACE}" \
                --selector="tekton.dev/pipelineRun=${PIPELINERUN}" \
                --output=json | \
            jq -r '
                .items[]
                | (.status.conditions // [] | map(select(.type == "Succeeded")) | .[0]) as $cond
                | select($cond.status == "False")
                | "\\(.metadata.labels["tekton.dev/pipelineTask"] // .metadata.name): \\($cond.reason) - \\($cond.message)"
            ' || true
        ''')
    }

    def lines = []
    if (failed_tasks) {
        lines += "Failed tasks:"
        lines += failed_tasks.split('\n').collect { "  ${it}" }
    }
    def url = konflux_ui_url(konflux_config, application, "pipelineruns/${pipelinerun_name}")
    if (url) {
        lines += "See ${url}"
    }
    return lines.join("\n")
}

// Build the URL of a page of a Konflux application in the Konflux UI.
//
// Parameters:
//   konflux_config:  map -- Konflux configuration (namespace, ui_url)
//   application:     string -- Name of the Konflux application
//   path:            string -- Path of the page relative to the application
//
// Returns the URL, or an empty string if `ui_url` is not configured.
def konflux_ui_url(konflux_config, application, path) {
    if (!konflux_config.ui_url || !application) {
        return ""
    }
    def ui_url = konflux_config.ui_url.replaceAll('/+$', '')
    return "${ui_url}/ns/${konflux_config.namespace}/applications/${application}/${path}"
}

return this
