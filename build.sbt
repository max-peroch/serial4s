import Dependencies._

ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "io.github.max-peroch"
ThisBuild / homepage     := Some(uri("https://github.com/max-peroch/serial4s"))
ThisBuild / developers   := List(
  Developer(
    "max-peroch",
    "max-peroch",
    "",
    uri("https://github.com/max-peroch")
  )
)
ThisBuild / scalafmtOnCompile := true
ThisBuild / licenses          := Seq(License.Apache2)
ThisBuild / scalacOptions     := Seq(
  "-Wunused:all",
  "-Werror"
)

// Linking a Scala Native binary needs a lot of memory; do one at a time.
Global / concurrentRestrictions += Tags.limit(NativeTags.Link, 1)

// Checked, in binary compatibility, against the version released before the one being built
// (`mimaReportBinaryIssues`). There is nothing to compare with until the first release.
lazy val againstLastRelease = Seq(
  mimaPreviousArtifacts := previousStableVersion.value
    .map(version => organization.value %% moduleName.value % version)
    .toSet
)

// The library is built for the JVM, Scala.js and Scala Native. What every
// platform shares (the port, the backends over the Posix and Win32 algebras,
// settings, errors, discovery) is in serial4s/shared; how a platform reaches
// the operating system is in serial4s/jvm (FFM), serial4s/native and
// serial4s/js.
lazy val serial4s = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("serial4s"))
  .settings(
    againstLastRelease,
    name := "serial4s",
    libraryDependencies ++= Seq(
      catsEffect,
      fs2Io,
      catsEffectTestkit,
      munit,
      munitCatsEffect
    )
  )
  .jvmSettings(
    // FFM (java.lang.foreign) is final in JDK 22: this keeps the build off newer-only APIs.
    scalacOptions ++= Seq("-release", "22"),
    // FFM needs native access. `deny` makes any missing grant a hard failure, so the tests
    // already run under the strict mode a later JDK is expected to make the default.
    Test / fork := true,
    Test / javaOptions ++= Seq(
      "--enable-native-access=ALL-UNNAMED",
      "--illegal-native-access=deny"
    )
  )
  // What the JVM and Scala Native share: picking the backend, the Win32 layer
  // over `Kernel32`, and the suites that run against the real calls, reached
  // through FFM on one and `extern` on the other.
  .platformsSettings(JVMPlatform, NativePlatform)(
    Compile / unmanagedSourceDirectories +=
      baseDirectory.value.getParentFile / "jvm-native" / "src" / "main" / "scala",
    Test / unmanagedSourceDirectories +=
      baseDirectory.value.getParentFile / "jvm-native" / "src" / "test" / "scala"
  )
  // cats-effect-testkit's scalacheck is built against Scala Native's
  // test-interface 0.5.8; the plugin brings a newer one, of the same 0.5 line.
  .nativeSettings(
    libraryDependencySchemes += "org.scala-native" % "test-interface_native0.5_3" % VersionScheme.Always,
    // The Windows CI runner's Visual Studio headers refuse a clang older than
    // their own release ("STL1000: Unexpected compiler version"); Microsoft's
    // documented switch lets the runner's LLVM compile Scala Native's runtime.
    nativeConfig ~= { config =>
      if (scala.util.Properties.isWin)
        config.withCompileOptions(
          _ :+ "-D_ALLOW_COMPILER_AND_STL_VERSION_MISMATCH"
        )
      else config
    }
  )

// OpenTelemetry for any `Serial`: spans and metrics. The tests read what is recorded
// through the OpenTelemetry Java SDK's testkit, so they run on the JVM only.
// No `againstLastRelease` yet: there is no earlier release of this artifact to compare with.
// Replace `mimaFailOnNoPrevious` by it (as on `serial4s`) once the artifact has been released.
lazy val serial4sOtel4s = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("serial4s-otel4s"))
  .dependsOn(serial4s)
  .settings(
    mimaFailOnNoPrevious := false,
    name                 := "serial4s-otel4s",
    libraryDependencies ++= Seq(otel4sCoreTrace, otel4sCoreMetrics)
  )
  .jvmSettings(
    scalacOptions ++= Seq("-release", "22"),
    libraryDependencies ++= Seq(
      munit,
      munitCatsEffect,
      catsEffectTestkit,
      otel4sOteljavaTestkit
    )
  )

lazy val root = rootProject
  .aggregate(
    serial4s.jvm,
    serial4s.js,
    serial4s.native,
    serial4sOtel4s.jvm,
    serial4sOtel4s.js,
    serial4sOtel4s.native
  )
  .settings(
    name           := "serial4s-root",
    publish / skip := true
  )
