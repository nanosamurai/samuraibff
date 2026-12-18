# SamuraiBFF CI and image publication

## Pull request validation

Pull requests targeting `master`, `implement-lean-final-tracks` or
`implement-lean-refinement-tracks` run the same checks, including while the
lean track spikes are stacked for review:

- `Clojure tests (PR gate)` via the lightweight `clojure -X:ci` plan
- `UI build (shadow-cljs release)`
- `Full backend test suite (Testcontainers)` via `clojure -X:test`
- `scan`, which runs the pinned open-source Gitleaks CLI against the complete
  repository history without injecting a repository secret

The Docker build uses `npm ci` with the committed lockfile, matching the UI
dependency graph checked by CI.

The UI job runs `npm audit --audit-level=high` against the locked dependencies
before compilation. When addressing advisories, update the affected direct
dependency pins and compatible transitive versions in `package-lock.json`,
including nested copies. Validate with `npm ci`, `npm audit`, `npm test`, and
`npm run ui:release`; keep the audit gate enabled.

The `app-builder-lib` overrides keep Electron packaging on a patched `tar` 8
release. Keep `node-gyp` on a version that supports its streaming extraction
API. Remove the overrides once the upstream toolchain supplies both fixes.

The repository ruleset for `master` must require all four checks before merge,
require the branch to be up to date, and prevent routine bypass. Workflow
triggers make checks run; the repository ruleset makes them merge
prerequisites.

Repository secrets are not available to workflows triggered from forks. Never
use `pull_request_target` to execute untrusted pull request code with secrets.

## Image publication

On pushes to `master`, `publish-image.yml` reuses the application, integration,
and Gitleaks workflows to validate the exact merged commit. The Docker build,
GHCR login, and push run only after every gate succeeds. A failed, cancelled,
or misconfigured gate therefore publishes no image.

The successful image is published as:

```text
ghcr.io/nanosamurai/samuraibff:sha-<git-sha>
```

Validation jobs have read-only permissions. The publication job receives
`packages: write` and the GitHub attestation permissions; the Gitleaks gate does
not require `GITLEAKS_LICENSE`.

### Image SBOM

The published image includes an SPDX JSON software bill of materials as a
GHCR-attached OCI attestation. The workflow validates the SBOM after the push
and also uploads it as a workflow artifact named
`sbom-samuraibff-<git-sha>`. Public repositories additionally publish a signed
GitHub artifact attestation; that signing step is skipped while the repository
is private.

Retrieve the canonical SBOM attached to an image with:

```bash
docker buildx imagetools inspect \
  ghcr.io/nanosamurai/samuraibff:sha-<git-sha> \
  --format "{{ json .SBOM.SPDX }}" > samuraibff.spdx.json
```

Deployment orchestration and environment-specific configuration remain owned
by the deployment repository.

### Runtime dependency maintenance

The runtime uses a digest-pinned Temurin Java 21 image on Ubuntu 24.04 LTS.
While the corresponding container release is pending, the Dockerfile replaces
both the builder JDK and runtime JRE with official Temurin archives and verifies
the architecture's pinned SHA-256 before extraction. Linux x64 uses
**21.0.13.1+2**, which fixes the accelerated Base64 decoder. Linux ARM64 retains
**21.0.13+9** until its glibc rebuild is published; the affected intrinsic is
x86-only. Architecture-specific stages keep `JAVA_VERSION` metadata consistent
with the installed archive. Unsupported architectures fail the build.
Preserve the base's CA certificates, native
libraries, timezones and UID 10001 when updating it. Verify `java --version` in
the final image; the base tag and an OS package scan do not establish the JRE
patch level. The Ubuntu LTS variant does not include Pebble. Clojure stays at
the existing version in `deps.edn`; this runtime patch does not require a
language or application dependency migration. The Linux unit, integration and UI
jobs select Temurin directly with `actions/setup-java@v4` and the exact
`java-version: '21.0.13+100000002.0.LTS'`. This is Adoptium's SemVer representation
of 21.0.13.1+2-LTS; setup-java includes the build metadata when matching this exact
version against its cache or vendor release list. Each job also verifies that
`java --version` reports `21.0.13.1+2`. CI uses setup-java's normal vendor selection;
the Docker builder and runtime retain their separate SHA-256 archive verification.

The runtime also retains `-XX:-UseBASE64Intrinsics` alongside its existing memory
option during rollout. A deployment that overrides `JAVA_TOOL_OPTIONS`, such as
one adding a Java agent, must preserve both options. Verify the effective setting
in the running application if relying on it; starting a separate Java process
does not report the application's flags. See the
[vendor advisory](https://access.redhat.com/security/vulnerabilities/RHSB-2026-018)
and [Temurin release](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2).

The bundled default Java truststore follows Oracle's
[eMudhra root-removal guidance](https://ops.java/emudhra). The build verifies
the emSign Root CA G1 fingerprint before deleting that exact alias if present,
then checks that all four roots named by the guidance are absent. TLS peers
chaining only to these removed roots will be rejected. Application-provided
truststores, including `javax.net.ssl.trustStore` overrides, need separate review.

The builder stage is pinned to `clojure:temurin-21-tools-deps-<tools version>-noble`
by its multi-arch index digest, because its JDK downloads dependencies over TLS.
Its bundled JDK is replaced before Java resolves dependencies or compiles code.
The build fails if the replacement JDK's default
truststore still contains emSign ECC Root CA - G3, emSign Root CA - G2 or AAA
Certificate Services. To bump it, pick a current `-noble` tag and keep tag and
digest together in the `FROM` line:

```bash
docker buildx imagetools inspect clojure:temurin-21-tools-deps-<version>-noble
docker run --rm clojure:temurin-21-tools-deps-<version>-noble@sha256:<index digest> \
  sh -c 'java -version; keytool -list -v -cacerts -storepass changeit | grep -E "Owner: CN=(emSign|AAA)"'
```

Use the index `Digest`, not a per-platform manifest digest. Verify the full
vendor/build for each supported architecture, then build the image. When removing
the archive replacement later, first verify that the pinned base itself supplies
the required fixed runtime; changing the base while retaining old archive pins
would reinstall an old JDK or JRE.

Jackson 2.x modules in `deps.edn` follow one BOM version; annotations use the
BOM's minor-only version. Keep the gRPC runtime and Buf gRPC generator aligned.
The gRPC client uses `grpc-netty` with its three Netty dependency roots pinned
to one patch release; verify every resolved Netty module has that same version.
This allows Netty security patches to be applied independently of gRPC's shaded
bundle. The current client uses plaintext connections within its configured
service network. If TLS is introduced, the unshaded transport uses Java 21's
built-in TLS/ALPN provider unless an explicitly managed native provider is added.
The application uses http-kit, Nimbus and JDK HttpClient for authentication,
and synchronous AWS clients. Jetty, Keycloak's Java client and the AWS async
Netty transport are not runtime dependencies; Cheshire is an explicit dependency.
AWS SDK modules also stay on one version because their shaded Jackson copy is
independent of the application Jackson pins. Kafka uses the maintained
`at.yawk.lz4` library; exclude the old `org.lz4` coordinate when updating Kafka.
Keep the Log4j API, implementation and bridges on the same patch version.

After dependency changes, run the full backend suite, UI build, UI and Electron
tests, and npm audit. Scan the final image with a current database and inspect
Netty Maven metadata and AWS's shaded Jackson version in the packaged jar:
flattened uberjars can hide shaded libraries from package scanners. Preserve
gRPC service-loader metadata and verify streaming, deadlines and round-robin
routing against the assembled jar as well as the dependency classpath.
The build adds missing gRPC Maven metadata from the same resolved basis used
to assemble the jar, and requires each known runtime class to be present.
Existing matching metadata is preserved; conflicting versions fail the build.
`clojure -M:build-test` verifies these evidence checks and runs in PR CI.
