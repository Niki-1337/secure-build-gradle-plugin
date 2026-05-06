package io.github.niki1337.securebuild.gradle

class SecurityExtension {

  /** Service name used in SBOMs and reports. Defaults to project.name. */
  String serviceName

  /** Dependency-Track API URL, for example http://dependency-track:8081. */
  String dtApiUrl

  // Dependency-Check external analyzers (disabled by default for isolated CI environments)
  /** Enable RetireJS analyzer (requires raw.githubusercontent.com access) */
  boolean enableRetireJs = false
  /** Enable CISA Known Exploited Vulnerabilities check (requires www.cisa.gov access) */
  boolean enableKnownExploited = false
  /** Enable hosted suppressions (requires dependency-check.github.io access) */
  boolean enableHostedSuppressions = false

  // Sonar
  String sonarHostUrl
  String sonarProjectKey
  String sonarProjectName
  String sonarToken

  /** Baseline branch for SonarQube New Code comparison, for example main, staging, or develop. */
  String baselineBranch

  /** Remote used to check whether baseline branches exist. Defaults to origin. */
  String baselineRemote

  // Exclusions
  String sonarExclusions = "**/wsdl/**,**/generated/**"
  String sonarTestExclusions = "**/it/external/**"
  String sonarCpdExclusions = "**/wsdl/**,**/generated/**"
  String sonarCoverageExclusions =
      "**/wsdl/**,**/generated/**,**/*Config.java,**/*Configuration.java,**/Application.java"

  // Local sonar control
  boolean allowLocalSonar = false

  // Coverage preference:
  // auto = use Kover when present, otherwise JaCoCo
  // jacoco = force JaCoCo
  // kover = force Kover and warn when Kover is missing
  String coverageProvider = "auto"

  // Kover XML report path for non-standard layouts.
  // When null, the plugin tries common report locations.
  String koverXmlPath

  // Multi-module support
  /** Force single-module behavior even when subprojects are present. */
  boolean forceSimpleMode = false

  /** Explicit list of modules to analyze. Empty means all modules with the Java plugin. */
  List<String> includedModules = []

  /** Modules excluded from analysis. */
  List<String> excludedModules = []
}
