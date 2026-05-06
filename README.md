# Secure Build Gradle Plugin

Gradle convention plugin for Java security analysis workflows. It wires common application security checks into a repeatable local and CI/CD flow without requiring every service repository to copy the same Gradle configuration.

## What It Configures

- SonarQube analysis for single-module and multi-module Java projects.
- OWASP Dependency-Check for SCA and dependency vulnerability reports.
- CycloneDX SBOM generation.
- JaCoCo coverage reports, with Kover detection for Kotlin projects.
- GitLab CI branch and merge request metadata for SonarQube.
- Local scan guardrails for protected release branches.

## Requirements

- Java 17+
- Gradle 8+
- SonarQube server and token, when running SonarQube analysis
- Internet access or an internal Maven proxy for resolving plugin dependencies

## Build Locally

```bash
./gradlew clean build
```

Publish to your local Maven cache:

```bash
./gradlew publishToMavenLocal
```

## Why Not Just Raw CI/CD?

You can wire SonarQube, Dependency-Check, CycloneDX, and coverage directly in CI/CD YAML. That works for one repository, but it becomes hard to keep consistent across many services. This plugin moves security build logic into a versioned Gradle convention instead of repeating it in every pipeline.

Compared with raw CI/CD scripts, this approach gives you:

- One versioned source of truth for security scanning behavior.
- Less duplicated YAML across service repositories.
- The same tasks locally and in CI/CD, so developers can run checks before pushing.
- Consistent report locations and formats for SAST, SCA, SBOM, and coverage outputs.
- Built-in single-module and multi-module handling.
- Centralized defaults for exclusions, branch naming, baseline branch detection, and protected branch guardrails.
- Easier rollout of scanner upgrades by releasing a new plugin version instead of editing every pipeline.
- Better portability across GitLab CI, GitHub Actions, Jenkins, and local developer machines.

CI/CD still runs the gates. The plugin keeps the build-time security logic reusable, testable, and easier to evolve.

## Examples

Runnable examples are available in [`examples`](./examples):

| Example | Purpose |
| --- | --- |
| [`examples/single-module`](./examples/single-module) | Minimal Java service using the plugin from this repository |
| [`examples/multi-module`](./examples/multi-module) | Root-level plugin setup for a multi-module Java build |

Run a lightweight smoke test:

```bash
./gradlew -p examples/single-module clean build --no-daemon
./gradlew -p examples/multi-module clean build --no-daemon
```

## Use In Another Gradle Project

After publishing locally, add the plugin repository to the target project's `settings.gradle`:

```groovy
pluginManagement {
  repositories {
    mavenLocal()
    gradlePluginPortal()
    mavenCentral()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    mavenLocal()
    mavenCentral()
  }
}
```

Apply the plugin in the root `build.gradle`:

```groovy
plugins {
  id "java"
  id "io.github.niki1337.securebuild.gradle-java" version "0.1.0"
}
```

For multi-module projects, apply it only in the root build file. The plugin detects Java subprojects and configures module-aware SonarQube, JaCoCo, Dependency-Check, and SBOM tasks.

## Configuration

```groovy
securityConventions {
  serviceName = "payments-api"

  sonarHostUrl = "https://sonarqube.example.com"
  sonarProjectKey = "payments-api"
  sonarProjectName = "Payments API"
  baselineBranch = "main"

  dtApiUrl = "https://dependency-track.example.com"

  includedModules = ["api", "service"]
  excludedModules = ["generated-client"]

  allowLocalSonar = false
  coverageProvider = "auto"

  enableRetireJs = false
  enableKnownExploited = false
  enableHostedSuppressions = false
}
```

Supported environment variables:

| Variable | Purpose |
| --- | --- |
| `SONAR_HOST_URL` | SonarQube server URL |
| `SONAR_PROJECT_KEY` | SonarQube project key |
| `SONAR_PROJECT_NAME` | SonarQube project name |
| `SONAR_TOKEN` | SonarQube analysis token |
| `SONAR_REFERENCE_BRANCH` | Explicit New Code reference branch |
| `SONAR_BASELINE_BRANCH` | Alternative New Code reference branch variable |
| `SONAR_BASELINE_REMOTE` | Remote used for baseline auto-detection, defaults to `origin` |
| `DT_API_URL` | Dependency-Track API URL used as an optional NVD mirror source |
| `NEXUS_MAVEN_PUBLIC_URL` | Optional Maven proxy for isolated CI environments |
| `NEXUS_USER` / `NEXUS_USERNAME` | Optional Maven proxy username |
| `NEXUS_PASS` / `NEXUS_PASSWORD` | Optional Maven proxy password |

Gradle properties with matching camel-case names are also supported, for example `sonarHostUrl`, `sonarProjectKey`, `sonarToken`, `baselineBranch`, and `dtApiUrl`.

## Tasks

| Task | Description |
| --- | --- |
| `sonar` | Runs SonarQube analysis when token and branch rules allow it |
| `sonarHelp` | Prints local SonarQube run instructions |
| `dependencyCheckAnalyze` | Runs OWASP Dependency-Check in single-module projects |
| `dependencyCheckAggregate` | Runs aggregate Dependency-Check in multi-module projects |
| `cyclonedxBom` / `cyclonedxDirectBom` | Generates CycloneDX SBOM output |
| `securityAnalyze` | Runs the available security analysis tasks |

Reports are written under `build/reports/`.

## Local SonarQube Runs

Local SonarQube analysis is opt-in. Use either a command-line flag:

```bash
SONAR_HOST_URL=https://sonarqube.example.com \
SONAR_PROJECT_KEY=my-service \
SONAR_TOKEN=token-value \
./gradlew sonar -PsonarLocal
```

Or allow it through the extension:

```groovy
securityConventions {
  allowLocalSonar = true
}
```

By default, local analysis is blocked on `staging` and `release/*` branches. CI pipelines can still run analysis on those branches.

## Baseline Branch Selection

The plugin chooses the SonarQube New Code reference branch in this order:

1. `securityConventions.baselineBranch`
2. `SONAR_REFERENCE_BRANCH`
3. `SONAR_BASELINE_BRANCH`
4. `baselineBranch` or `sonarBaselineBranch` Gradle property
5. Auto-detection from `staging`, `dev`, `develop`, `main`, `master`

## Publishing

Publish to Maven Local:

```bash
./gradlew publishToMavenLocal
```

Publish to a private Maven repository:

```bash
NEXUS_URL=https://repo.example.com/repository/releases \
NEXUS_USER=username \
NEXUS_PASS=password \
./gradlew publish
```

Use repository credentials only through CI/CD variables or a local secret store. Do not commit credentials.

## Support The Project

If this plugin is useful for your team or lab, the best ways to support it are:

- Star the repository so other AppSec and platform engineers can find it.
- Share your use case in an issue: project type, Gradle version, CI system, scanners, and what this plugin helped standardize.
- Open bug reports with a minimal reproduction, Java version, Gradle version, and relevant build logs.
- Request integrations for tools such as DefectDojo, Dependency-Track, Trivy, Semgrep, or custom internal scanners.
- Contribute examples, test projects, documentation fixes, and CI/CD templates.

For private adoption, enterprise rollout, CI/CD integration, or security automation consulting, contact the maintainer through the public profile.

## License

Apache License 2.0. See [LICENSE](./LICENSE).
