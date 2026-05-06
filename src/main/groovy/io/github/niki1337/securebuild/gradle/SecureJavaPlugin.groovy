package io.github.niki1337.securebuild.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.plugins.UnknownPluginException
import org.gradle.api.tasks.testing.Test

class SecureJavaPlugin implements Plugin<Project> {

  @Override
  void apply(Project project) {
    def ext = project.extensions.create("securityConventions", SecurityExtension)

    // CycloneDX uses Maven Resolver, which can contact repo.maven.apache.org
    // In isolated CI, Maven Central can be unreachable, causing network errors and long retries
    // Solution: create ~/.m2/settings.xml with a configurable repository mirror
    ensureMavenSettings(project)
    // Safety net: short timeouts and no retries when repository mirroring is unavailable
    System.setProperty("aether.connector.connectTimeout", "3000")
    System.setProperty("aether.connector.requestTimeout", "3000")
    System.setProperty("http.retryMax", "0")
    System.setProperty("aether.connector.retryCount", "0")

    // Always apply SonarQube, Dependency-Check, and CycloneDX
    applyPluginCompat(project, "org.sonarqube", "org.sonarqube.gradle.SonarQubePlugin")
    applyPluginCompat(project, "org.owasp.dependencycheck", "org.owasp.dependencycheck.gradle.DependencyCheckPlugin")
    applyPluginCompat(project, "org.cyclonedx.bom", "org.cyclonedx.gradle.CyclonedxPlugin")

    // Multi-module project? subprojects are available during apply because settings.gradle has already been processed
    boolean isMultiModule = !project.subprojects.isEmpty()

    if (isMultiModule) {
      // Configure CycloneDX on subprojects before evaluationDependsOnChildren while they are not evaluated yet
      configureMultiModuleCycloneDxEarly(project)

      // Ensure all subprojects are evaluated before root afterEvaluate
      project.evaluationDependsOnChildren()

      configureDependencyCheck(project, ext)
      configureMultiModuleDependencyCheckAggregate(project)

      project.afterEvaluate {
        configureMultiModuleCycloneDxLate(project, ext)

        if (extGetBool(ext, "forceSimpleMode", false)) {
          // User explicitly selected single-module mode
          configureCoverageAndSonar(project, ext)
          configureHelperTasks(project)
        } else {
          configureMultiModuleCoverageAndSonar(project, ext)
          configureMultiModuleHelperTasks(project)
        }
      }
    } else {
      // Single-module flow
      configureCycloneDx(project, ext)
      configureDependencyCheck(project, ext)

      project.afterEvaluate {
        configureCoverageAndSonar(project, ext)
        configureHelperTasks(project)
      }
    }
  }

  // =============================================================================
  // Multi-module: Coverage + Sonar
  // =============================================================================

  void configureMultiModuleCoverageAndSonar(Project rootProject, SecurityExtension ext) {
    // A) Collect Java subprojects
    def javaSubprojects = collectJavaSubprojects(rootProject, ext)

    if (javaSubprojects.isEmpty()) {
      rootProject.logger.warn("secure-java: no Java subprojects found. Skipping multi-module configuration.")
      return
    }

    rootProject.logger.lifecycle("secure-java: multi-module mode, modules: ${javaSubprojects.collect { it.name }}")

    // B) For each subproject: JaCoCo and per-subproject SonarQube properties
    def coverageXmlPaths = []

    javaSubprojects.each { Project sub ->
      // Apply JaCoCo only when it is not already applied
      boolean hasTests = sub.file("src/test/java").exists() || sub.file("src/test/groovy").exists()

      if (hasTests && !hasPlugin(sub, "jacoco")) {
        sub.pluginManager.apply("jacoco")
        configureJacoco(sub)
      }

      // Collect coverage paths from all subprojects with JaCoCo, including user-managed configurations
      if (hasPlugin(sub, "jacoco")) {
        coverageXmlPaths << buildPath(sub, "reports/jacoco/test/jacocoTestReport.xml")
      }

      // Per-subproject SonarQube properties
      configureSubprojectSonar(sub, ext)
    }

    // C) Root-level SonarQube
    configureRootSonar(rootProject, ext, coverageXmlPaths)

    // D) Task dependencies
    configureMultiModuleSonarTask(rootProject, ext, javaSubprojects)
  }

  /**
   * Collects subprojects with java/java-library plugins, respecting include/exclude filters.
   */
  List<Project> collectJavaSubprojects(Project rootProject, SecurityExtension ext) {
    def subs = rootProject.subprojects.findAll { Project sub ->
      hasPlugin(sub, "java") || hasPlugin(sub, "java-library")
    }.toList()

    if (ext.includedModules) {
      subs = subs.findAll { ext.includedModules.contains(it.name) }
    }
    if (ext.excludedModules) {
      subs = subs.findAll { !ext.excludedModules.contains(it.name) }
    }

    return subs
  }

  /**
   * SonarQube properties for a single subproject (sources, binaries, coverage, libraries).
   */
  void configureSubprojectSonar(Project sub, SecurityExtension ext) {
    sub.sonarqube {
      properties {
        // Sources come from sourceSets instead of hard-coded paths, including generated sources
        def javaSrcDirs = []
        try {
          javaSrcDirs = sub.sourceSets.main.java.srcDirs.findAll { it.exists() }
        } catch (Exception ignored) {}

        if (javaSrcDirs) {
          property "sonar.sources", javaSrcDirs.collect { normalizePath(it) }.join(",")
        } else {
          property "sonar.sources", ""
        }

        // Tests with a guard for projects without a test sourceSet
        def testSrcDirs = []
        try {
          def testSS = sub.sourceSets.findByName("test")
          if (testSS) {
            testSrcDirs = testSS.java.srcDirs.findAll { it.exists() }
          }
        } catch (Exception ignored) {}

        if (testSrcDirs) {
          property "sonar.tests", testSrcDirs.collect { normalizePath(it) }.join(",")
        } else {
          property "sonar.tests", ""
        }

        // Binaries
        property "sonar.java.binaries", buildPath(sub, "classes/java/main")

        if (testSrcDirs) {
          property "sonar.java.test.binaries", buildPath(sub, "classes/java/test")
        }

        // Libraries
        def runtimeLibs = sub.configurations.findByName("runtimeClasspath")?.files?.collect { normalizePath(it) }?.join(",")
        def testLibs = sub.configurations.findByName("testRuntimeClasspath")?.files?.collect { normalizePath(it) }?.join(",")
        if (runtimeLibs) property "sonar.java.libraries", runtimeLibs
        if (testLibs) property "sonar.java.test.libraries", testLibs

        // Per-subproject coverage
        if (hasPlugin(sub, "jacoco")) {
          property "sonar.coverage.jacoco.xmlReportPaths",
            buildPath(sub, "reports/jacoco/test/jacocoTestReport.xml")
        }

        // Exclusions
        property "sonar.exclusions", ext.sonarExclusions
        property "sonar.test.exclusions", ext.sonarTestExclusions
        property "sonar.cpd.exclusions", ext.sonarCpdExclusions
        property "sonar.coverage.exclusions", ext.sonarCoverageExclusions
      }
    }
  }

  /**
   * Root-level SonarQube properties: host, key, token, branch, baseline.
   * Does not set sonar.sources/tests/binaries on root because root has no sources.
   */
  void configureRootSonar(Project rootProject, SecurityExtension ext, List<String> coverageXmlPaths) {
    def hostUrl = ext.sonarHostUrl ?: envOrProp(rootProject, "SONAR_HOST_URL", "sonarHostUrl")
    def projectKey = ext.sonarProjectKey ?: envOrProp(rootProject, "SONAR_PROJECT_KEY", "sonarProjectKey")
    def projectName = ext.sonarProjectName ?: envOrProp(rootProject, "SONAR_PROJECT_NAME", "sonarProjectName") ?: rootProject.name
    def token = ext.sonarToken ?: envOrProp(rootProject, "SONAR_TOKEN", "sonarToken")

    def branch = currentGitBranch(rootProject)
    def ci = isCI()

    def isMR = (System.getenv("CI_PIPELINE_SOURCE") == "merge_request_event")
    def mrKey = System.getenv("CI_MERGE_REQUEST_IID")
    def mrBranch = System.getenv("CI_MERGE_REQUEST_SOURCE_BRANCH_NAME")
    def mrTarget = System.getenv("CI_MERGE_REQUEST_TARGET_BRANCH_NAME")

    def refBranch = resolveReferenceBranch(rootProject, ext)

    rootProject.logger.lifecycle("Sonar branch = '${branch}' (CI=${ci})")
    rootProject.logger.lifecycle("New code reference = '${refBranch}'")
    if (refBranch && refBranch == branch) {
      rootProject.logger.lifecycle("Reference branch '${refBranch}' equals current branch - skipping sonar.newCode.referenceBranch to avoid SonarQube error")
    }

    rootProject.sonarqube {
      properties {
        if (hostUrl) property "sonar.host.url", hostUrl
        if (projectKey) property "sonar.projectKey", projectKey
        property "sonar.projectName", projectName
        if (token) property "sonar.token", token

        property "sonar.projectBaseDir", normalizePath(rootProject.projectDir)
        property "sonar.java.source", "21"
        property "sonar.sourceEncoding", "UTF-8"

        // Root has no sources, so do not set sonar.sources/tests/binaries

        // Aggregate coverage paths
        if (coverageXmlPaths) {
          property "sonar.coverage.jacoco.xmlReportPaths", coverageXmlPaths.join(",")
        }

        if (refBranch && refBranch != branch) {
          property "sonar.newCode.referenceBranch", refBranch
        }

        if (ci) {
          if (isMR && mrKey && mrBranch && mrTarget) {
            property "sonar.pullrequest.key", mrKey
            property "sonar.pullrequest.branch", mrBranch
            property "sonar.pullrequest.base", mrTarget
          } else {
            property "sonar.branch.name", branch
          }
        } else {
          property "sonar.branch.name", branch
        }
      }
    }
  }

  /**
   * Task dependencies and guards for the SonarQube task in multi-module mode.
   */
  void configureMultiModuleSonarTask(Project rootProject, SecurityExtension ext, List<Project> javaSubprojects) {
    def token = ext.sonarToken ?: envOrProp(rootProject, "SONAR_TOKEN", "sonarToken")
    def branch = currentGitBranch(rootProject)
    def ci = isCI()
    def refBranch = resolveReferenceBranch(rootProject, ext)

    if (rootProject.tasks.findByName("sonar")) {
      rootProject.tasks.named("sonar").configure { t ->
        // Dependencies from all subprojects
        javaSubprojects.each { Project sub ->
          ["compileJava", "compileTestJava", "processResources"].each { taskName ->
            if (sub.tasks.findByName(taskName)) t.dependsOn(sub.tasks.named(taskName))
          }
          if (hasPlugin(sub, "jacoco") && sub.tasks.findByName("jacocoTestReport")) {
            t.dependsOn(sub.tasks.named("jacocoTestReport"))
          }
        }

        if (rootProject.tasks.findByName("dependencyCheckAggregate")) {
          t.dependsOn("dependencyCheckAggregate")
        } else if (rootProject.tasks.findByName("dependencyCheckAnalyze")) {
          t.dependsOn("dependencyCheckAnalyze")
        }

        t.onlyIf {
          boolean hasToken = (token != null && token.trim())
          boolean localFlag = rootProject.hasProperty("sonarLocal") || extGetBool(ext, "allowLocalSonar", false)

          if (ci) return hasToken

          if (!localFlag || !hasToken) return false

          if (isProtectedBranch(branch) && !extGetBool(ext, "allowLocalSonar", false)) {
            throw new GradleException("""
==============================================================
 SonarQube: branch '${branch}' is protected
==============================================================
Local analysis is disabled for staging and release/*

Switch to a feature branch:
  git checkout feature/my-feature
  ./gradlew sonar -PsonarLocal

If you really need this, allow it explicitly:
  securityConventions { allowLocalSonar = true }
==============================================================
""".stripIndent())
          }

          return true
        }

        t.doFirst {
          rootProject.logger.lifecycle("Sonar branch = '${branch}' (CI=${ci})")
          rootProject.logger.lifecycle("Multi-module: ${javaSubprojects.collect { it.name }}")
          if (refBranch) {
            rootProject.logger.lifecycle("New code reference = '${refBranch}'")
          } else {
            rootProject.logger.lifecycle("New code reference = <not set> (no baseline branch found)")
          }
        }
      }
    }

    // sonarHelp
    if (!rootProject.tasks.findByName("sonarHelp")) {
      rootProject.tasks.register("sonarHelp") {
        group = "verification"
        description = "Shows how to run SonarQube locally (multi-module)"
        doLast {
          println """
==============================================================
 SonarQube Local Run (Multi-Module)
==============================================================
Modules: ${javaSubprojects.collect { it.name }}

Set:
  SONAR_HOST_URL / SONAR_PROJECT_KEY / SONAR_TOKEN

Run (Windows):
  gradlew.bat sonar -PsonarLocal

Run (Mac/Linux):
  ./gradlew sonar -PsonarLocal

Current git branch: ${branch}
Reference branch: ${refBranch ?: "<auto-not-found>"}

Manual override examples:
  - env:   SONAR_REFERENCE_BRANCH=develop
  - prop:  ./gradlew sonar -PsonarLocal -PsonarReferenceBranch=develop
  - ext:   securityConventions { baselineBranch = "develop" }
==============================================================
"""
        }
      }
    }
  }

  // =============================================================================
  // Multi-module: Dependency-Check aggregate
  // =============================================================================

  void configureMultiModuleDependencyCheckAggregate(Project rootProject) {
    rootProject.afterEvaluate {
      if (rootProject.tasks.findByName("dependencyCheckAggregate")) {
        rootProject.tasks.named("dependencyCheckAggregate").configure { t ->
          // CycloneDX SBOM is generated in the subproject with bootJar
          rootProject.subprojects.each { sub ->
            if (sub.tasks.findByName("bootJar")) t.dependsOn(sub.tasks.named("bootJar"))
            if (sub.tasks.findByName("cyclonedxDirectBom") && sub.tasks.findByName("cyclonedxDirectBom").enabled) {
              t.dependsOn(sub.tasks.named("cyclonedxDirectBom"))
            } else if (sub.tasks.findByName("cyclonedxBom") && sub.tasks.findByName("cyclonedxBom").enabled) {
              t.dependsOn(sub.tasks.named("cyclonedxBom"))
            }
          }
        }

        // In multi-module mode, dependencyCheckAnalyze is not useful on root because root has no Java configurations.
        // Redirect to dependencyCheckAggregate because it scans all subprojects.
        if (rootProject.tasks.findByName("dependencyCheckAnalyze")) {
          rootProject.tasks.named("dependencyCheckAnalyze").configure { t ->
            t.dependsOn("dependencyCheckAggregate")
            t.enabled = false
          }
          rootProject.logger.lifecycle("secure-java: multi-module -> dependencyCheckAnalyze redirected to dependencyCheckAggregate")
        }
      }
    }
  }

  // =============================================================================
  // Multi-module: Helper tasks
  // =============================================================================

  void configureMultiModuleHelperTasks(Project rootProject) {
    if (!rootProject.tasks.findByName("securityAnalyze")) {
      rootProject.tasks.register("securityAnalyze") {
        group = "verification"
        description = "Runs CycloneDX + Dependency-Check + tests/coverage across all modules"
        dependsOn {
          def list = []
          rootProject.subprojects.each { sub ->
            if (sub.tasks.findByName("test")) list << sub.tasks.named("test")
          }
          if (rootProject.tasks.findByName("cyclonedxDirectBom")) list << "cyclonedxDirectBom"
          else if (rootProject.tasks.findByName("cyclonedxBom")) list << "cyclonedxBom"
          if (rootProject.tasks.findByName("dependencyCheckAggregate")) list << "dependencyCheckAggregate"
          else if (rootProject.tasks.findByName("dependencyCheckAnalyze")) list << "dependencyCheckAnalyze"
          return list
        }
      }
    }
  }

  // =============================================================================
  // Utility
  // =============================================================================

  /**
   * Creates ~/.m2/settings.xml with a repository mirror when the file does not exist.
   * CycloneDX uses Maven Resolver, which contacts Maven Central by default.
   * In isolated CI, Maven Central can be unavailable, so requests are redirected through a configurable mirror.
   */
  static void ensureMavenSettings(Project p) {
    def nexusUrl = envOrProp(p, "NEXUS_MAVEN_PUBLIC_URL", "nexusMavenPublicUrl")
    if (!nexusUrl) return
    def nexusUsername = envOrPropAny(p, ["NEXUS_USER", "NEXUS_USERNAME"], "nexusUsername")
    def nexusPassword = envOrPropAny(p, ["NEXUS_PASS", "NEXUS_PASSWORD"], "nexusPassword")

    def m2Dir = new File(System.getProperty("user.home"), ".m2")
    def settingsFile = new File(m2Dir, "settings.xml")
    if (settingsFile.exists()) return  // do not overwrite

    try {
      m2Dir.mkdirs()
      def serverBlock = ""
      if (nexusUsername && nexusPassword) {
        serverBlock = """
  <servers>
    <server>
      <id>nexus</id>
      <username>${escapeXml(nexusUsername)}</username>
      <password>${escapeXml(nexusPassword)}</password>
    </server>
  </servers>
"""
      }
      settingsFile.text = """\
<?xml version="1.0" encoding="UTF-8"?>
<settings>
  <mirrors>
    <mirror>
      <id>nexus</id>
      <mirrorOf>*</mirrorOf>
      <url>${nexusUrl}</url>
    </mirror>
  </mirrors>
${serverBlock}
</settings>
""".stripIndent()
      p.logger.lifecycle("secure-java: created ~/.m2/settings.xml -> mirror *  ${nexusUrl}")
    } catch (Throwable e) {
      p.logger.warn("secure-java: failed to create ~/.m2/settings.xml: ${e.message}")
    }
  }

  static boolean isCI() {
    return System.getenv("GITLAB_CI") || System.getenv("CI")
  }

  static String normalizePath(Object path) {
    if (path == null) return null
    String s = (path instanceof File) ? ((File) path).absolutePath : path.toString()
    return s.replace('\\', '/')
  }

  static String buildPath(Project p, String... parts) {
    def base = normalizePath(p.layout.buildDirectory.get().asFile)
    def tail = parts.join('/')
    return "${base}/${tail}"
  }

  static String envOrProp(Project p, String envName, String propName = null) {
    def v = System.getenv(envName)
    if (v != null && v.toString().trim()) return v.toString().trim()

    if (propName) {
      def pv = p.findProperty(propName)
      if (pv != null && pv.toString().trim()) return pv.toString().trim()

      def sv = System.getProperty(propName)
      if (sv != null && sv.toString().trim()) return sv.toString().trim()
    }

    return null
  }

  static void applyPluginCompat(Project p, String pluginId, String implementationClass) {
    try {
      p.pluginManager.apply(pluginId)
      return
    } catch (UnknownPluginException ignored) {
      // init.gradle classpath mode can load plugin classes without registering plugin ids.
    }

    Class pluginClass = Class.forName(implementationClass, true, SecureJavaPlugin.class.classLoader)
    p.pluginManager.apply(pluginClass.asSubclass(Plugin))
  }

  static String envOrPropAny(Project p, List<String> envNames, String propName = null) {
    for (String envName : envNames) {
      def v = System.getenv(envName)
      if (v != null && v.toString().trim()) return v.toString().trim()
    }

    if (propName) {
      def pv = p.findProperty(propName)
      if (pv != null && pv.toString().trim()) return pv.toString().trim()

      def sv = System.getProperty(propName)
      if (sv != null && sv.toString().trim()) return sv.toString().trim()
    }

    return null
  }

  static String escapeXml(Object value) {
    if (value == null) return ""
    return value.toString()
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&apos;")
  }

  /**
   * Safely sets a property on an extension or object.
   * Supports Gradle Property<T> API (Property, ListProperty, etc.)
   */
  static void trySet(Object obj, String name, Object value) {
    try {
      def prop = obj."$name"
      if (prop instanceof Property) {
        ((Property) prop).set(value)
      } else {
        obj."$name" = value
      }
    } catch (Throwable ignored) {}
  }

  static boolean hasPlugin(Project p, String id) {
    return p.pluginManager.hasPlugin(id) || p.plugins.findPlugin(id) != null
  }

  static Object extGet(def ext, String name) {
    try {
      return (ext != null && ext.hasProperty(name)) ? ext."$name" : null
    } catch (Throwable ignored) {
      return null
    }
  }

  static String extGetStr(def ext, String name) {
    def v = extGet(ext, name)
    def s = v?.toString()
    return (s != null && s.trim()) ? s.trim() : null
  }

  static boolean extGetBool(def ext, String name, boolean defVal = false) {
    def v = extGet(ext, name)
    if (v == null) return defVal
    if (v instanceof Boolean) return (Boolean) v
    return v.toString().trim().equalsIgnoreCase("true")
  }

  static String execGit(Project p, List<String> args) {
    // In CI, never run git commands - all info comes from env vars.
    // Running git during configuration time breaks Configuration Cache.
    if (System.getenv("CI") != null) return null
    try {
      def proc = new ProcessBuilder(args)
        .directory(p.rootDir)
        .redirectErrorStream(true)
        .start()
      def output = proc.inputStream.text?.trim()
      def exitCode = proc.waitFor()
      return exitCode == 0 ? output : null
    } catch (Exception ignored) {
      return null
    }
  }

  static String currentGitBranch(Project p) {
    // CI: branch pipeline
    def b = System.getenv("CI_COMMIT_BRANCH")
    if (b && b.trim()) return b.trim()

    // CI: merge request pipeline (CI_COMMIT_BRANCH is empty for MRs)
    b = System.getenv("CI_MERGE_REQUEST_SOURCE_BRANCH_NAME")
    if (b && b.trim()) return b.trim()

    // CI: fallback - CI_COMMIT_REF_NAME is always set by GitLab
    b = System.getenv("CI_COMMIT_REF_NAME")
    if (b && b.trim()) return b.trim()

    // local dev - safe, no CC issues outside CI
    def out = execGit(p, ["git", "rev-parse", "--abbrev-ref", "HEAD"])
    if (out && out.trim()) return out.trim()

    return "unknown"
  }

  static boolean isProtectedBranch(String branch) {
    if (!branch) return false
    return branch == "staging" || branch.startsWith("release/")
  }

  static boolean gitBranchExists(Project p, String remote, String branch) {
    if (!branch?.trim()) return false

    // 1) local branch
    def local = execGit(p, ["git", "show-ref", "--verify", "--quiet", "refs/heads/${branch}"])
    if (local != null) return true

    // 2) remote tracking branch
    if (remote?.trim()) {
      def remoteRef = execGit(p, ["git", "show-ref", "--verify", "--quiet", "refs/remotes/${remote}/${branch}"])
      if (remoteRef != null) return true
    }

    // 3) last resort: try ls-remote (works if network/remote reachable)
    if (remote?.trim()) {
      def ls = execGit(p, ["git", "ls-remote", "--heads", remote, branch])
      if (ls && ls.trim()) return true
    }

    return false
  }

  /**
   * Selects the reference branch (baseline) for sonar.newCode.referenceBranch
   *
   * Priority:
   * 1) Explicit value (extension / env / Gradle property)
   * 2) Auto: staging -> dev -> develop -> main -> master (first existing branch)
   */
  static String resolveReferenceBranch(Project p, def ext) {
    // explicit
    def explicit =
      extGetStr(ext, "baselineBranch") ?:
      extGetStr(ext, "sonarReferenceBranch") ?:
      envOrProp(p, "SONAR_REFERENCE_BRANCH", "sonarReferenceBranch") ?:
      envOrProp(p, "SONAR_BASELINE_BRANCH", "sonarBaselineBranch") ?:
      (p.findProperty("baselineBranch")?.toString()?.trim()) ?:
      (p.findProperty("sonarBaselineBranch")?.toString()?.trim())

    if (explicit) return explicit

    // remote (optional)
    def remote =
      extGetStr(ext, "baselineRemote") ?:
      envOrProp(p, "SONAR_BASELINE_REMOTE", "sonarBaselineRemote") ?:
      "origin"

    def candidates = ["staging", "dev", "develop", "main", "master"]
    for (String c : candidates) {
      if (gitBranchExists(p, remote, c)) return c
    }

    // When no branch is found, do not set referenceBranch; SonarQube uses the project default
    return null
  }

  // =============================================================================
  // CycloneDX: common task configuration
  // =============================================================================

  /**
   * Configures CycloneDX tasks through the Property API (.set() on tasks).
   * The extension is not enough because CycloneDX copies values when tasks are created.
   * Used for both single-module and multi-module projects.
   */
  void configureCycloneDxExtension(Project p, String serviceName, String serviceVersion) {
    p.tasks.configureEach { t ->
      if (!t.name.toLowerCase().startsWith("cyclonedx")) return
      try { t.getIncludeConfigs().set(["runtimeClasspath"] as List<String>) } catch (Throwable ignored) {}
      try { t.getSkipConfigs().set(["testRuntimeClasspath", "testCompileClasspath", "compileClasspath"] as List<String>) } catch (Throwable ignored) {}
      try { t.getComponentName().set(serviceName) } catch (Throwable ignored) {}
      try { t.getComponentVersion().set(serviceVersion) } catch (Throwable ignored) {}
      try { t.getIncludeBomSerialNumber().set(false) } catch (Throwable ignored) {}
      try { t.getIncludeLicenseText().set(false) } catch (Throwable ignored) {}
      try { t.getIncludeMetadataResolution().set(false) } catch (Throwable ignored) {}
    }
  }

  // =============================================================================
  // CycloneDX: Multi-module
  // =============================================================================

  /**
   * In multi-module mode, the SBOM is generated only from the subproject with bootJar (the deployable artifact).
   * The root project has no dependencies, while other subprojects can duplicate entries.
   */
  /**
   * Multi-module CycloneDX is configured in two phases.
   *
   * Phase 1 (apply-time, before evaluation): apply CycloneDX to all subprojects,
   *   disable it on root.
   * Phase 2 (afterEvaluate): disable CycloneDX tasks on subprojects without bootJar,
   *   configure them on subprojects with bootJar.
   */
  void configureMultiModuleCycloneDxEarly(Project rootProject) {
    // Disable CycloneDX on root because it has no dependencies
    rootProject.tasks.configureEach { t ->
      if (t.name.toLowerCase().startsWith("cyclonedx")) {
        t.enabled = false
      }
    }

    // Apply CycloneDX to all subprojects before evaluation
    rootProject.subprojects { sub ->
      applyPluginCompat(sub, "org.cyclonedx.bom", "org.cyclonedx.gradle.CyclonedxPlugin")
    }
  }

  void configureMultiModuleCycloneDxLate(Project rootProject, SecurityExtension ext) {
    Project bootJarProject = null

    rootProject.subprojects.each { sub ->
      boolean isBootApp = sub.tasks.findByName("bootJar") != null

      if (isBootApp) {
        bootJarProject = sub
        def service = ext.serviceName ?: sub.name
        def version = (sub.version?.toString() ?: "unspecified")

        // Configure CycloneDX through extensions.configure plus explicit .set()
        configureCycloneDxExtension(sub, service, version)
      } else {
        sub.tasks.configureEach { t ->
          if (t.name.toLowerCase().startsWith("cyclonedx")) {
            t.enabled = false
          }
        }
      }
    }

    // Root CycloneDX delegates to the bootJar subproject and copies the result
    // CI can call `gradle cyclonedxDirectBom` (root task), so root must
    // publish the SBOM from the bootJar subproject (deployable artifact)
    if (bootJarProject != null) {
      def bootSub = bootJarProject
      ["cyclonedxDirectBom", "cyclonedxBom"].each { taskName ->
        def rootTask = rootProject.tasks.findByName(taskName)
        def subTask = bootSub.tasks.findByName(taskName)
        if (rootTask != null && subTask != null) {
          rootTask.enabled = true
          rootTask.dependsOn(subTask)
          def reportDir = (taskName == "cyclonedxDirectBom") ? "cyclonedx-direct" : "cyclonedx"
          rootTask.doLast {
            def srcDir = new File(bootSub.layout.buildDirectory.get().asFile, "reports/${reportDir}")
            def dstDir = new File(rootProject.layout.buildDirectory.get().asFile, "reports/${reportDir}")
            if (srcDir.exists()) {
              rootProject.copy {
                from srcDir
                into dstDir
              }
              rootProject.logger.lifecycle("secure-java: CycloneDX SBOM copied from :${bootSub.name} -> root (${dstDir})")
            }
          }
        }
      }
    }
  }

  // =============================================================================
  // CycloneDX: Single-module
  // =============================================================================

  void configureCycloneDx(Project p, SecurityExtension ext) {
    p.plugins.withId("org.cyclonedx.bom") {
      p.afterEvaluate {
        def service = ext.serviceName ?: p.name
        def version = (p.version?.toString() ?: "unspecified")
        configureCycloneDxExtension(p, service, version)
      }
    }
  }

  // =============================================================================
  // Dependency-Check (used in both single-module and multi-module projects)
  // =============================================================================

  void configureDependencyCheck(Project p, SecurityExtension ext) {
    // Set system properties EARLY - before DC plugin reads configuration
    // These MUST be set at configuration time, not execution time
    System.setProperty("analyzer.retirejs.enabled", "false")
    System.setProperty("analyzer.node.audit.enabled", "false")
    System.setProperty("analyzer.node.package.enabled", "false")
    System.setProperty("analyzer.ossindex.enabled", "false")
    System.setProperty("hosted.suppressions.enabled", "false")
    System.setProperty("hosted.suppressions.forceupdate", "false")
    // Disable CISA KEV - requires www.cisa.gov
    System.setProperty("analyzer.knownexploited.enabled", "false")
    System.setProperty("odc.dataMirroring.enabled", "false")

    p.afterEvaluate {
      def dtApiUrl = ext.dtApiUrl ?: envOrProp(p, "DT_API_URL", "dtApiUrl")

      p.dependencyCheck {
        formats = ["HTML", "JSON", "SARIF", "XML"]
        outputDirectory = buildPath(p, "reports/dependency-check")
        scanDependencies = true

        scanSet = [
          buildPath(p, "libs"),
          buildPath(p, "reports/cyclonedx-direct/bom.json"),
          buildPath(p, "reports/cyclonedx/bom.json")
        ]

        scanConfigurations = [
          "runtimeClasspath",
          "productionRuntimeClasspath",
          "bootArchives"
        ]

        // =====================================================================
        // NVD Configuration - use internal mirror ONLY
        // =====================================================================
        nvd {
          if (dtApiUrl) {
            datafeedUrl = "${dtApiUrl}/mirror/nvd/nvdcve-2.0-{0}.json.gz"
          }
          validForHours = 24
          // NVD API is disabled by default when no apiKey is set
        }

        // =====================================================================
        // DISABLE ALL EXTERNAL DATA SOURCES (for isolated CI environments)
        // =====================================================================

        analyzers {
          // RetireJS - requires raw.githubusercontent.com
          retirejs {
            enabled = false
          }
          // Node audit - requires external API
          nodeAudit {
            enabled = false
          }
          // Node package - requires external API
          nodePackage {
            enabled = false
          }
          // OSS Index - requires ossindex.sonatype.org
          ossIndex {
            enabled = false
          }
          // knownExploited removed in dependency-check 12.x
        }

        // Hosted suppressions - requires dependency-check.github.io
        hostedSuppressions {
          enabled = false
        }

        // Don't fail on update/analysis errors - critical for isolated environments
        failOnError = false
        failBuildOnCVSS = 11  // Never fail (max CVSS is 10)
      }

      if (p.tasks.findByName("dependencyCheckAnalyze")) {
        p.tasks.named("dependencyCheckAnalyze").configure { t ->
          if (p.tasks.findByName("cyclonedxDirectBom")) t.dependsOn("cyclonedxDirectBom")
          else if (p.tasks.findByName("cyclonedxBom")) t.dependsOn("cyclonedxBom")
          if (p.tasks.findByName("bootJar")) t.dependsOn("bootJar")
        }
      }
    }
  }

  // =============================================================================
  // Coverage and SonarQube (single-module flow)
  // =============================================================================

  void configureCoverageAndSonar(Project p, SecurityExtension ext) {
    boolean koverPresent = hasPlugin(p, "org.jetbrains.kotlinx.kover") || hasPlugin(p, "kover")
    String provider = (ext.coverageProvider ?: "auto").toLowerCase()

    if (provider == "auto") {
      provider = koverPresent ? "kover" : "jacoco"
    }
    if (provider == "kover" && !koverPresent) {
      p.logger.warn("coverageProvider=kover, but the Kover plugin was not found. Falling back to JaCoCo.")
      provider = "jacoco"
    }

    String coverageXmlPath
    if (provider == "kover") {
      coverageXmlPath = resolveKoverXmlPath(p, ext)
      if (!coverageXmlPath) {
        p.logger.warn("Could not detect the Kover XML report path. Set securityConventions { koverXmlPath = '...' }")
      }
    } else {
      p.pluginManager.apply("jacoco")
      configureJacoco(p)
      coverageXmlPath = buildPath(p, "reports/jacoco/test/jacocoTestReport.xml")
    }

    configureSonar(p, ext, coverageXmlPath, provider)
  }

  void configureJacoco(Project p) {
    p.jacoco { toolVersion = "0.8.13" }

    if (p.tasks.findByName("jacocoTestReport")) {
      p.tasks.named("jacocoTestReport").configure { t ->
        t.dependsOn("test")
        t.reports {
          xml.required = true
          html.required = false
          csv.required = false
        }
      }
    }

    p.tasks.withType(Test).configureEach { Test t ->
      t.useJUnitPlatform()
      if (p.tasks.findByName("jacocoTestReport")) t.finalizedBy("jacocoTestReport")
      t.reports.junitXml.required = true
      t.reports.html.required = true
    }
  }

  String resolveKoverXmlPath(Project p, SecurityExtension ext) {
    if (ext.koverXmlPath?.trim()) return normalizePath(p.file(ext.koverXmlPath))

    def candidates = [
      p.file("build/reports/kover/report.xml"),
      p.file("build/reports/kover/xml/report.xml"),
      p.file("build/reports/kover/merged/xml/report.xml"),
      p.file("build/reports/kover/merged/report.xml")
    ]
    def existing = candidates.find { it.exists() }
    if (existing) return normalizePath(existing)

    if (p.tasks.findByName("koverXmlReport")) {
      if (p.tasks.findByName("sonar")) p.tasks.named("sonar").configure { it.dependsOn("koverXmlReport") }
      return normalizePath(p.file("build/reports/kover/report.xml"))
    }
    if (p.tasks.findByName("koverMergedXmlReport")) {
      if (p.tasks.findByName("sonar")) p.tasks.named("sonar").configure { it.dependsOn("koverMergedXmlReport") }
      return normalizePath(p.file("build/reports/kover/merged/xml/report.xml"))
    }
    return null
  }

  void configureSonar(Project p, SecurityExtension ext, String coverageXmlPath, String provider) {
    def hostUrl = ext.sonarHostUrl ?: envOrProp(p, "SONAR_HOST_URL", "sonarHostUrl")
    def projectKey = ext.sonarProjectKey ?: envOrProp(p, "SONAR_PROJECT_KEY", "sonarProjectKey")
    def projectName = ext.sonarProjectName ?: envOrProp(p, "SONAR_PROJECT_NAME", "sonarProjectName") ?: p.name
    def token = ext.sonarToken ?: envOrProp(p, "SONAR_TOKEN", "sonarToken")

    def branch = currentGitBranch(p)
    def ci = isCI()

    // MR vars (GitLab)
    def isMR = (System.getenv("CI_PIPELINE_SOURCE") == "merge_request_event")
    def mrKey = System.getenv("CI_MERGE_REQUEST_IID")
    def mrBranch = System.getenv("CI_MERGE_REQUEST_SOURCE_BRANCH_NAME")
    def mrTarget = System.getenv("CI_MERGE_REQUEST_TARGET_BRANCH_NAME")

    def refBranch = resolveReferenceBranch(p, ext)

    p.logger.lifecycle("Sonar branch = '${branch}' (CI=${ci})")
    p.logger.lifecycle("New code reference = '${refBranch}'")
    if (refBranch && refBranch == branch) {
      p.logger.lifecycle("Reference branch '${refBranch}' equals current branch - skipping sonar.newCode.referenceBranch to avoid SonarQube error")
    }

    def runtimeLibs = p.configurations.findByName("runtimeClasspath")?.files?.collect { normalizePath(it) }?.join(",")
    def testLibs = p.configurations.findByName("testRuntimeClasspath")?.files?.collect { normalizePath(it) }?.join(",")

    p.sonarqube {
      properties {
        if (hostUrl) property "sonar.host.url", hostUrl
        if (projectKey) property "sonar.projectKey", projectKey
        property "sonar.projectName", projectName
        if (token) property "sonar.token", token

        property "sonar.projectBaseDir", normalizePath(p.projectDir)
        property "sonar.sources", normalizePath(p.file("src/main/java"))
        property "sonar.tests", normalizePath(p.file("src/test/java"))
        property "sonar.java.source", "21"
        property "sonar.sourceEncoding", "UTF-8"

        property "sonar.exclusions", ext.sonarExclusions
        property "sonar.test.exclusions", ext.sonarTestExclusions
        property "sonar.cpd.exclusions", ext.sonarCpdExclusions
        property "sonar.coverage.exclusions", ext.sonarCoverageExclusions

        property "sonar.java.binaries", buildPath(p, "classes/java/main")
        property "sonar.java.test.binaries", buildPath(p, "classes/java/test")

        if (runtimeLibs) property "sonar.java.libraries", runtimeLibs
        if (testLibs) property "sonar.java.test.libraries", testLibs

        if (coverageXmlPath) {
          property "sonar.coverage.jacoco.xmlReportPaths", coverageXmlPath
        }

        if (refBranch && refBranch != branch) {
          property "sonar.newCode.referenceBranch", refBranch
        }

        if (ci) {
          if (isMR && mrKey && mrBranch && mrTarget) {
            property "sonar.pullrequest.key", mrKey
            property "sonar.pullrequest.branch", mrBranch
            property "sonar.pullrequest.base", mrTarget
          } else {
            property "sonar.branch.name", branch
          }
        } else {
          property "sonar.branch.name", branch
        }
      }
    }

    if (p.tasks.findByName("sonar")) {
      p.tasks.named("sonar").configure { t ->
        ["compileJava", "compileTestJava", "processResources"].each { name ->
          if (p.tasks.findByName(name)) t.dependsOn(name)
        }
        if (provider == "jacoco" && p.tasks.findByName("jacocoTestReport")) t.dependsOn("jacocoTestReport")
        if (p.tasks.findByName("dependencyCheckAnalyze")) t.dependsOn("dependencyCheckAnalyze")

        t.onlyIf {
          boolean hasToken = (token != null && token.trim())
          boolean localFlag = p.hasProperty("sonarLocal") || extGetBool(ext, "allowLocalSonar", false)

          if (ci) return hasToken

          if (!localFlag || !hasToken) return false

          if (isProtectedBranch(branch) && !extGetBool(ext, "allowLocalSonar", false)) {
            throw new GradleException("""
==============================================================
 SonarQube: branch '${branch}' is protected
==============================================================
Local analysis is disabled for staging and release/*

Switch to a feature branch:
  git checkout feature/akala
  ./gradlew sonar -PsonarLocal

If you really need this, allow it explicitly:
  securityConventions { allowLocalSonar = true }
==============================================================
""".stripIndent())
          }

          return true
        }

        t.doFirst {
          p.logger.lifecycle("Sonar branch = '${branch}' (CI=${ci})")
          if (refBranch) {
            p.logger.lifecycle("New code reference = '${refBranch}'")
          } else {
            p.logger.lifecycle("New code reference = <not set> (no baseline branch found)")
          }
        }
      }
    }

    if (!p.tasks.findByName("sonarHelp")) {
      p.tasks.register("sonarHelp") {
        group = "verification"
        description = "Shows how to run SonarQube locally"
        doLast {
          println """
==============================================================
 SonarQube Local Run
==============================================================
Set:
  SONAR_HOST_URL / SONAR_PROJECT_KEY / SONAR_TOKEN

Run (Windows):
  gradlew.bat sonar -PsonarLocal

Run (Mac/Linux):
  ./gradlew sonar -PsonarLocal

Current git branch: ${branch}
Reference branch: ${refBranch ?: "<auto-not-found>"}

Manual override examples:
  - env:   SONAR_REFERENCE_BRANCH=develop
  - prop:  ./gradlew sonar -PsonarLocal -PsonarReferenceBranch=develop
  - ext:   securityConventions { baselineBranch = "develop" }

Coverage provider: ${provider}
Coverage XML path: ${coverageXmlPath ?: "<not set>"}
==============================================================
"""
        }
      }
    }
  }

  // =============================================================================
  // Aggregate tasks (single-module)
  // =============================================================================

  void configureHelperTasks(Project p) {
    if (!p.tasks.findByName("securityAnalyze")) {
      p.tasks.register("securityAnalyze") {
        group = "verification"
        description = "Runs CycloneDX + Dependency-Check (+ tests/coverage where applicable)"
        dependsOn {
          def list = []
          if (p.tasks.findByName("test")) list << "test"
          if (p.tasks.findByName("cyclonedxDirectBom")) list << "cyclonedxDirectBom"
          else if (p.tasks.findByName("cyclonedxBom")) list << "cyclonedxBom"
          if (p.tasks.findByName("dependencyCheckAnalyze")) list << "dependencyCheckAnalyze"
          return list
        }
      }
    }
  }
}
