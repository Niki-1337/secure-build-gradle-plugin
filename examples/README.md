# Examples

These examples show how to use the plugin before publishing it to a plugin portal or private Maven repository. Each example resolves the plugin from this repository through `pluginManagement { includeBuild("../..") }`.

## Single-Module Example

```bash
./gradlew -p examples/single-module clean build --no-daemon
./gradlew -p examples/single-module tasks --group verification
```

Optional security tasks:

```bash
./gradlew -p examples/single-module cyclonedxDirectBom --no-daemon
./gradlew -p examples/single-module dependencyCheckAnalyze --no-daemon
```

Run SonarQube locally only when you have a server and token:

```bash
SONAR_HOST_URL=https://sonarqube.example.com \
SONAR_PROJECT_KEY=secure-build-gradle-single-module-example \
SONAR_TOKEN=token-value \
./gradlew -p examples/single-module sonar -PsonarLocal --no-daemon
```

## Multi-Module Example

```bash
./gradlew -p examples/multi-module clean build --no-daemon
./gradlew -p examples/multi-module sonarHelp --no-daemon
```

Optional security tasks:

```bash
./gradlew -p examples/multi-module cyclonedxDirectBom --no-daemon
./gradlew -p examples/multi-module dependencyCheckAggregate --no-daemon
```

The examples intentionally use only standard Java code so the first build stays small and easy to inspect.
