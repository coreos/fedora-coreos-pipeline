node {
    checkout scm
    // these are script global vars
    pipeutils = load("utils.groovy")
    pipecfg = pipeutils.load_pipecfg()
    libcloud = load("libcloud.groovy")
    gc_policy_data = pipeutils.load_gc()
}

def brew_principal = pipecfg.brew?.principal
def brew_profile = pipecfg.brew?.profile
def konflux = pipecfg.konflux ?: [:]

properties([
    pipelineTriggers([]),
    parameters([
      choice(name: 'STREAM',
             choices: pipeutils.get_streams_choices(pipecfg),
             description: 'CoreOS stream to release'),
      string(name: 'VERSION',
             description: 'CoreOS version to release',
             defaultValue: '',
             trim: true),
      string(name: 'KONFLUX_SNAPSHOT',
             description: 'Konflux Snapshot used for this build',
             defaultValue: '',
             trim: true),
      string(name: 'ADDITIONAL_ARCHES',
             description: "Override additional architectures (space-separated). " +
                          "Use 'none' to only release for x86_64. " +
                          "Supported: ${pipeutils.get_supported_additional_arches().join(' ')}",
             defaultValue: "",
             trim: true),
      booleanParam(name: 'ALLOW_MISSING_ARCHES',
                   defaultValue: false,
                   description: 'Allow release to continue even with missing architectures'),
      // Default to true for CLOUD_REPLICATION because the only case
      // where we are running the job by hand is when we're doing a
      // production release and we want to replicate there. Defaulting
      // to true means there is less opportunity for human error.
      booleanParam(name: 'CLOUD_REPLICATION',
                   defaultValue: true,
                   description: 'Force cloud image replication'),
      string(name: 'COREOS_ASSEMBLER_IMAGE',
             description: 'Override coreos-assembler image to use',
             defaultValue: "",
             trim: true)
    ] + pipeutils.add_hotfix_parameters_if_supported()),
    buildDiscarder(logRotator(
        numToKeepStr: '200',
        artifactNumToKeepStr: '200'
    )),
    durabilityHint('PERFORMANCE_OPTIMIZED')
])

def build_description = "[${params.STREAM}]"

// Reload pipecfg if a hotfix build was provided. The reason we do this here
// instead of loading the right one upfront is so that we don't modify the
// parameter definitions above and their default values.
if (params.PIPECFG_HOTFIX_REPO || params.PIPECFG_HOTFIX_REF) {
    node {
        pipecfg = pipeutils.load_pipecfg(params.PIPECFG_HOTFIX_REPO, params.PIPECFG_HOTFIX_REF)
        build_description = "[${params.STREAM}-${pipecfg.hotfix.name}]"
    }
}

// no way to make a parameter required directly so manually check
// https://issues.jenkins-ci.org/browse/JENKINS-3509
if (params.VERSION == "") {
    throw new Exception("Missing VERSION parameter!")
}

// runtime parameter always wins
def cosa_img = params.COREOS_ASSEMBLER_IMAGE
cosa_img = cosa_img ?: pipeutils.get_cosa_img(pipecfg, params.STREAM)
def basearches = []
if (params.ADDITIONAL_ARCHES != "none") {
    basearches = params.ADDITIONAL_ARCHES.split() as List
    basearches = basearches ?: pipeutils.get_additional_arches(pipecfg, params.STREAM)
}

// we always release for x86_64
basearches += 'x86_64'
// make sure there are no duplicates
basearches = basearches.unique()

def stream_info = pipecfg.streams[params.STREAM]

build_description += "[${basearches.join(' ')}][${params.VERSION}]"
currentBuild.description = "${build_description} Waiting"

// Create a Konflux Release resource and return its name
// Returns null if the releasePlan is not available
def createKonfluxRelease(namespace, releasePlan, snapshot, kubeconfig) {
    // Verify that the releasePlan exists
    def exitCode = sh(
        script: "KUBECONFIG=${kubeconfig} oc get releaseplan ${releasePlan} -n ${namespace} >/dev/null 2>&1",
        returnStatus: true
    )
    if (exitCode != 0) {
        echo "ReleasePlan '${releasePlan}' not available in namespace '${namespace}', skipping Konflux release"
        return null
    }

    def manifest = """\
apiVersion: appstudio.redhat.com/v1alpha1
kind: Release
metadata:
  generateName: release-container-image-
  namespace: ${namespace}
  labels:
    release.appstudio.openshift.io/automated: "false"
    release.appstudio.openshift.io/author: jenkins
spec:
  releasePlan: ${releasePlan}
  snapshot: ${snapshot}
"""
    return shwrapCapture("KUBECONFIG=${kubeconfig} oc create -f - -o jsonpath='{.metadata.name}' <<< '${manifest}'").trim()
}

// Take a lock for the stream to make sure only one of these run at a
// time and also synchronize with the kola-upgrade job. Take this lock
// early (i.e. don't wait for all the arch specific locks) and hold it
// so we can synchronize with the kola-upgrade job.
try {
lock(resource: "release-${params.STREAM}") {
// Also lock version-arch-specific locks to make sure these builds are finished.
def locks = basearches.collect{[resource: "release-${params.VERSION}-${it}"]}
lock(resource: locks.remove(0).resource, extra: locks) {
    // We should probably try to change this behavior in the coreos-ci-lib
    // So we won't need to handle the secret case here.
    // Request 5Gi: in the worst case, we need to upload 4 container images in
    // parallel via supermin and each VM is 1G.
    // Bumped from 4608Mi/1cpu: releases #813/#814/#817/#819/#820 OOMed
    // (pod OOMKilled, and once with an explicit
    // "OSError: [Errno 12] Cannot allocate memory") during the Fetch
    // Artifacts stage while buildfetching ostree+kubevirt+extensions-container
    // +legacy-oscontainer across 4 archs sequentially in the same pod.
    def cosaPodDefinition =  [cpu: "2", memory: "5120Mi", image: cosa_img,
            serviceAccount: "jenkins"]
    if (brew_profile) {
        cosaPodDefinition = [cpu: "2", memory: "5120Mi", image: cosa_img,
            serviceAccount: "jenkins",
            secrets: ["brew-keytab", "brew-ca:ca.crt:/etc/pki/ca.crt",
                      "koji-conf:koji.conf:/etc/koji.conf",
                      "krb5-conf:krb5.conf:/etc/krb5.conf"]]
    }
    cosaPod(cosaPodDefinition) {
        currentBuild.description = "${build_description} Running"

        def s3_stream_dir = pipeutils.get_s3_streams_dir(pipecfg, params.STREAM)
        def gcp_image = ""

        def uploading_to_brew = (brew_profile && !stream_info.skip_brew_upload)

        // Fetch metadata files for the build we are interested in
        stage('Fetch Metadata') {
            def (url, ref) = pipeutils.get_source_config_for_stream(pipecfg, params.STREAM)
            def variant = stream_info.variant ? "--variant ${stream_info.variant}" : ""
            pipeutils.shwrapWithAWSBuildUploadCredentials("""
            cosa init --branch ${ref} ${variant} ${url}
            cosa buildfetch --build=${params.VERSION} \
                --arch=all --url=s3://${s3_stream_dir}/builds \
                --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG}
            """)
        }

        def missing_arches = false
        def builtarches = shwrapCapture("""
                          cosa shell -- cat builds/builds.json | \
                              jq -r '.builds | map(select(.id == \"${params.VERSION}\"))[].arches[]'
                          """).split() as Set
        assert builtarches.contains("x86_64"): "The x86_64 architecture was not in builtarches."
        if (!builtarches.containsAll(basearches)) {
            if (params.ALLOW_MISSING_ARCHES) {
                warn("Some requested architectures did not successfully build!")
                basearches = builtarches.intersect(basearches)
                missing_arches = true
            } else {
                echo "ERROR: Some requested architectures did not successfully build"
                echo "ERROR: Detected built architectures: $builtarches"
                echo "ERROR: Requested base architectures: $basearches"
                currentBuild.result = 'FAILURE'
                return
            }
        }

        if (params.KONFLUX_SNAPSHOT) {
            stage('Konflux Release') {
                if (!konflux.api_url || !konflux.token_credential || !konflux.namespace ||
                        !stream_info.konflux_application) {
                    error("Missing Konflux configuration.")
                }

                withEnv(["KONFLUX_API_URL=${konflux.api_url}",
                         "KONFLUX_NAMESPACE=${konflux.namespace}",
                         "KONFLUX_SNAPSHOT=${params.KONFLUX_SNAPSHOT}",
                         "KUBECONFIG=/tmp/konflux-kubeconfig"]) {
                    withCredentials([string(credentialsId: konflux.token_credential,
                                            variable: 'KONFLUX_API_TOKEN')]) {
                        // Fetch the snapshot and extract the containerImage
                        shwrap('''
                            oc login \
                                --server="${KONFLUX_API_URL}" \
                                --token="${KONFLUX_API_TOKEN}" \
                                >/dev/null
                        ''')
                        def snapshot_json = shwrapCapture('''
                            oc get snapshot ${KONFLUX_SNAPSHOT} --namespace="${KONFLUX_NAMESPACE}" -o json
                        ''')
                        def snapshot = readJSON(text: snapshot_json)
                        // The Snapshot holds every component of the application
                        // (e.g. `disk-images-<stream>`). The component holding the
                        // container image has the same name as the Konflux application.
                        def component = snapshot.spec.components.find { c ->
                            c.name == stream_info.konflux_application
                        }
                        if (!component) {
                            error("Component ${stream_info.konflux_application} not found in Konflux Snapshot ${params.KONFLUX_SNAPSHOT}")
                        }
                        def container_image = component.containerImage
                        env.KONFLUX_APPLICATION = snapshot.spec.application

                        // Get image access configuration (with optional proxy)
                        def access_config = pipeutils.getImageAccessConfig(
                            image: container_image,
                            proxy_domain: konflux.proxy_domain,
                            auth_user: konflux.token_credential,
                            auth_password: 'KONFLUX_API_TOKEN'
                        )
                        container_image = access_config.image

                        // Verify that the image version matches VERSION
                        def image_version = shwrapCapture("""
                            ${access_config.login_cmd} && skopeo inspect ${access_config.auth_file_arg} \
                                -n --retry-times 3 docker://${container_image} | \
                                jq -r '.Labels."org.opencontainers.image.version"'
                        """).trim()

                        if (image_version != params.VERSION) {
                            error("Version mismatch: VERSION=${params.VERSION} but image has version ${image_version}")
                        }

                        // Create the Konflux Release (oc is already logged in)
                        def release_name = createKonfluxRelease(
                            KONFLUX_NAMESPACE, KONFLUX_APPLICATION, KONFLUX_SNAPSHOT, env.KUBECONFIG
                        )

                        if (!release_name) {
                            // ReleasePlan not available, skip the release polling
                            return
                        }

                        echo "Created Konflux Release: ${release_name}"

                        // Poll for release completion (10 minutes timeout, 30s interval)
                        def max_attempts = 20
                        def attempt = 0
                        def release_status = ""

                        while (attempt < max_attempts) {
                            attempt++
                            echo "Waiting for release ${release_name}... (attempt ${attempt}/${max_attempts})"

                            release_status = shwrapCapture("""
                                oc get release ${release_name} -n ${KONFLUX_NAMESPACE} \
                                    -o jsonpath='{.status.conditions[?(@.type=="Released")].reason}'
                            """).trim()

                            if (release_status == "Succeeded") {
                                echo "Konflux Release ${release_name} succeeded!"
                                break
                            } else if (release_status == "Failed") {
                                def message = shwrapCapture("""
                                    oc get release ${release_name} -n ${KONFLUX_NAMESPACE} \
                                        -o jsonpath='{.status.conditions[?(@.type=="Released")].message}'
                                """).trim()
                                error("Konflux Release failed: ${message}")
                            }

                            sleep(30)
                        }

                        if (release_status != "Succeeded") {
                            error("Konflux Release timed out after 10 minutes")
                        }
                    }
                }
            }
        }

        // Update description based on updated set of architectures
        build_description = "[${params.STREAM}][${basearches.join(' ')}][${params.VERSION}]"
        currentBuild.description = "${build_description} Running"

        // Fetch Artifact files for pieces we still need to upload. Note that we
        // need to do this early in this job before we've run any stages that
        // modify/update meta.json because buildfetch will re-download and
        // overwrite meta.json.
        stage('Fetch Artifacts') {
            for (basearch in basearches) {
                // We need to fetch a few artifacts if they were built.
                def fetch_artifacts = ['ostree', 'kubevirt', 'extensions-container', 'legacy-oscontainer']
                // remove from the list any artifacts that weren't built
                def meta = readJSON(text: shwrapCapture("cosa meta --build=${params.VERSION} --arch=${basearch} --dump"))
                fetch_artifacts.retainAll(meta.images.keySet())
                // fetch the artifacts for this architecture
                def fetch_args = fetch_artifacts.collect{"--artifact=${it}"}
                pipeutils.shwrapWithAWSBuildUploadCredentials("""
                time -v cosa buildfetch --build=${params.VERSION} \
                    --url=s3://${s3_stream_dir}/builds    \
                    --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG} \
                    --arch=${basearch} ${fetch_args.join(' ')}
                """)
            }
        }

        for (basearch in basearches) {
            def meta = readJSON(text: shwrapCapture("cosa meta --build=${params.VERSION} --arch=${basearch} --dump"))

            // For production streams, if the GCP image is in an image family
            // then promote the GCP image so that it will be the chosen image
            // in the image family and deprecate all others.
            // `ore gcloud promote-image` does this for us.
            if ((meta.gcp?.image) && (meta.gcp?.family) &&
                        (stream_info.type == 'production')) {
                tryWithCredentials([file(variable: 'GCP_IMAGE_UPLOAD_CONFIG',
                                         credentialsId: 'gcp-image-upload-config')]) {
                    stage("GCP ${basearch}: Image Promotion") {
                        shwrap("""
                        ore gcloud promote-image \
                            --log-level=INFO \
                            --project=${meta.gcp.project} \
                            --json-key \${GCP_IMAGE_UPLOAD_CONFIG} \
                            --family=${meta.gcp.family} \
                            --image=${meta.gcp.image}
                        """)
                    }
                }
            }


            if (params.CLOUD_REPLICATION) {
                libcloud.replicate_to_clouds(pipecfg, basearch, params.VERSION, params.STREAM)
            }
        }

        def registry_repos = pipeutils.get_registry_repos(
                                pipecfg, params.STREAM, params.VERSION)

        // [config.yaml name -> [meta.json artifact name, meta.json toplevel name, tag suffix]]
        // The config.yaml name is the name used in the `registry_repos` object. The
        // meta.json artifact name is the "cosa name" for the artifact (in the `images`
        // object). The top-level name is the key inserted with the pushed info. The tag
        // suffix is needed to avoid the containers clashing in the OCP ART monorepo. It
        // could be made configurable in the future. For now since FCOS doesn't need it and
        // OCP ART doesn't actually care what the tag name is (it's just to stop GC), we
        // hardcode it.
        def push_containers = ['oscontainer': ['ostree', 'base-oscontainer'],
                               'kubevirt': ['kubevirt', 'kubevirt'],
                               'extensions': ['extensions-container', 'extensions-container'],
                               'legacy_oscontainer': ['legacy-oscontainer', 'oscontainer']]

        // XXX: hack: on releases that don't support pushing the
        // base-oscontainer, remove it from the list.
        def schema = "/usr/lib/coreos-assembler/v1.json"
        assert utils.pathExists(schema) : "cosa image missing ${schema}"
        if (shwrapRc("jq -e '.optional|contains([\"base-oscontainer\"])' ${schema}") != 0) {
            push_containers.remove('oscontainer')
        }

        // filter out those not defined in the config
        push_containers.keySet().retainAll(registry_repos.keySet())

        // filter out those not built. this step makes the assumption that if an
        // image isn't built for x86_64, then we don't upload it at all
        def meta_x86_64 = readJSON(text: shwrapCapture("cosa meta --build=${params.VERSION} --arch=x86_64 --dump"))
        def artifacts = meta_x86_64.images.keySet()

        // in newer Groovy, retainAll can take a closure, which would be nicer here
        for (key in (push_containers.keySet() as List)) {
            if (!(push_containers[key][0] in artifacts)) {
                push_containers.remove(key)
            }
        }

        if (push_containers) {
            stage("Push Containers") {
                parallel push_containers.collectEntries{configname, val -> [configname, {
                    if (!registry_repos?."${configname}") {
                        echo "No registry repo config for ${configname}. Skipping"
                        return
                    }
                    withCredentials([file(variable: 'REGISTRY_SECRET',
                                          credentialsId: 'oscontainer-push-registry-secret')]) {
                        def repos = registry_repos[configname]
                        def (artifact, metajsonname) = val
                        for (repo in repos) {
                            def tag_args = repo.tags.collect{"--tag=$it"}
                            def v2s2_arg = repo.v2s2 ? "--v2s2" : ""
                            shwrap("""
                            export COSA_SUPERMIN_MEMORY=1024 # this really shouldn't require much RAM
                            cp \${REGISTRY_SECRET} tmp/push-secret-${metajsonname}
                            cosa supermin-run /usr/lib/coreos-assembler/cmd-push-container-manifest \
                                --auth=tmp/push-secret-${metajsonname} \
                                --repo=${repo.repo} ${tag_args.join(' ')} \
                                --artifact=${artifact} --metajsonname=${metajsonname} \
                                --build=${params.VERSION} ${v2s2_arg}
                            rm tmp/push-secret-${metajsonname}
                            """)
                        }
                    }
                }]}
            }
        }

        if (uploading_to_brew) {
            stage('Brew Upload') {
                def tag = pipecfg.streams[params.STREAM].brew_tag
                for (arch in basearches) {
                    def state = false
                    // The koji/brew NVR is constructed like so:
                    // Name = "rhcos-$arch", like `rhcos-x86_64`
                    // Version = Everything before `-` in RHCOS version
                    // Release = Everything after `-` in RHCOS version
                    //
                    // Example: RHCOS Build ID: 414.92.202307170903-0 for x86_64
                    //   Name = rhcos-x86_64
                    //   Version = 414.92.202307170903
                    //   Release = 0
                    //   NVR = rhcos-x86_64-414.92.202307170903-0
                    def nvr = "rhcos-${arch}-${params.VERSION}"
                    state = shwrapCapture("""
                    coreos-assembler koji-upload search \
                        --nvr ${nvr} \
                        --keytab "/run/kubernetes/secrets/brew-keytab/brew.keytab" \
                        --owner ${brew_principal} \
                        --profile ${brew_profile} \
                        --build ${params.VERSION}
                    """)
                    // Check if no Brew upload was done yet
                    // State 1 means brew build complete
                    // See for more build state info:
                    // https://pagure.io/koji/blob/master/f/www/kojiweb/builds.chtml#_27
                    // https://pagure.io/koji/blob/master/f/tests/test_cli/test_import.py#_73
                    if (state != "1") {
                        shwrap("""
                            coreos-assembler koji-upload \
                                upload --reserve-id \
                                --keytab "/run/kubernetes/secrets/brew-keytab/brew.keytab" \
                                --build ${params.VERSION} \
                                --retry-attempts 6 \
                                --buildroot builds \
                                --owner ${brew_principal} \
                                --profile ${brew_profile} \
                                --tag ${tag} \
                                --arch ${arch}
                         """)
                    }
                    else {
                        echo("Skipping Brew Upload. Brew build ${nvr} found.")
                        echo("Validating tag ${tag}.")
                        shwrap("""
                            coreos-assembler koji-upload ensure-tag \
                                --nvr ${nvr} \
                                --build ${params.VERSION} \
                                --keytab "/run/kubernetes/secrets/brew-keytab/brew.keytab" \
                                --owner ${brew_principal} \
                                --profile ${brew_profile} \
                                --tag ${tag}
                        """)
                    }
                }
            }
        }
        // Trigger the GC job only if `gc-policy.yaml` exists, which currently applies only to FCOS.
        if (gc_policy_data) {
            stage('Fork Garbage Collection') {
                build job: 'garbage-collection', wait: false, parameters: [
                    string(name: 'STREAM', value: params.STREAM),
                    booleanParam(name: 'DRY_RUN', value: false)
                ]
            }
        }
        stage('Publish') {
            pipeutils.withAWSBuildUploadCredentials() {
                // Since some of the earlier operations (like AWS replication) only modify
                // the individual meta.json files we need to re-generate the release metadata
                // to get the new info and upload it back to s3.
                def arch_args = basearches.collect{"--arch ${it}"}.join(" ")
                def acl = pipecfg.s3.acl ?: 'public-read'
                shwrap("""
                cosa generate-release-meta --build-id ${params.VERSION} --workdir .
                cosa buildupload --build=${params.VERSION} --skip-builds-json \
                    ${arch_args} s3 --aws-config-file=\${AWS_BUILD_UPLOAD_CONFIG} \
                    --acl=${acl} ${s3_stream_dir}/builds
                """)

                def bucket_prefix = "${pipecfg.s3.bucket}/${pipecfg.s3.builds_key}"

                // make AMIs public if not already the case
                if (!pipecfg.clouds?.aws?.public) {
                    def rc = shwrapRc("""
                    cosa shell -- plume make-amis-public \
                        --version ${params.VERSION} \
                        --stream ${params.STREAM} \
                        --bucket-prefix ${bucket_prefix} \
                        --aws-credentials \${AWS_BUILD_UPLOAD_CONFIG}
                    """)
                    // see https://github.com/coreos/coreos-assembler/pull/3277
                    if (rc == 77) {
                        warn("Failed to make AMIs public in some regions")
                    } else if (rc != 0) {
                        error("plume make-amis-public exited with code ${rc}")
                    }
                }

                if (pipecfg.misc?.generate_release_index) {
                    shwrap("""
                    cosa shell -- plume update-release-index \
                        --version ${params.VERSION} \
                        --stream ${params.STREAM} \
                        --bucket-prefix ${bucket_prefix} \
                        --aws-credentials \${AWS_BUILD_UPLOAD_CONFIG}
                    """)
                }
            }
        }

        pipeutils.tryWithMessagingCredentials() {
            stage("Sign OS Container") {
                def s3_sigs_dir = "${pipecfg.s3.bucket}/${pipecfg.s3.oci_sigs_key}"
                pipeutils.shwrapWithAWSBuildUploadCredentials("""
                cosa sign --build=${params.VERSION} \
                    robosignatory --s3-sigstore ${s3_sigs_dir} \
                    --aws-config-file \${AWS_BUILD_UPLOAD_CONFIG} \
                    --extra-fedmsg-keys stream=${params.STREAM} \
                    --oci --gpgkeypath /etc/pki/rpm-gpg \
                    --fedmsg-conf=\${FEDORA_MESSAGING_CONF}
                """)
            }

            // and now that the release is published and signed, announce it!
            def basearch_args = basearches.collect{"--basearch ${it}"}.join(" ")
            shwrap("""
            /usr/lib/coreos-assembler/fedmsg-broadcast --fedmsg-conf=\${FEDORA_MESSAGING_CONF} \
                stream.release --build ${params.VERSION} ${basearch_args} --stream ${params.STREAM}
            """)
        }

        if (!missing_arches && stream_info['build_node_images']) {
            for (release in stream_info['build_node_images']) {
                build job: 'build-node-image', wait: false, parameters: ([
                    string(name: 'RELEASE', value: release)
                ])
            }
        }

        currentBuild.result = 'SUCCESS'
        currentBuild.description = "${build_description} ✓"
}}} // cosaPod and both locks finish here
} catch (e) {
    currentBuild.result = 'FAILURE'
    throw e
} finally {
    def stream = params.STREAM
    if (pipecfg.hotfix) {
        stream += "-${pipecfg.hotfix.name}"
    }
    // The cosaPod agent can disappear on failure, so notify from a separate node.
    node {
        pipeutils.trySlackSend(message: ":bullettrain_front: release #${env.BUILD_NUMBER} <${env.BUILD_URL}|:jenkins:> <${env.RUN_DISPLAY_URL}|:ocean:> [${stream}][${basearches.join(' ')}] (${params.VERSION})")
    }
}
