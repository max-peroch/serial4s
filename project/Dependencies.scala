import sbt._

object Dependencies {

  private val catsEffectVersion = "3.7.1"
  private val fs2Version        = "3.16.0"
  private val otel4sVersion     = "1.2.0"

  // Effects & streaming
  val catsEffect = "org.typelevel" %% "cats-effect" % catsEffectVersion
  val fs2Io      = "co.fs2"        %% "fs2-io"      % fs2Version

  // Telemetry
  val otel4sCoreTrace   = "org.typelevel" %% "otel4s-core-trace" % otel4sVersion
  val otel4sCoreMetrics =
    "org.typelevel" %% "otel4s-core-metrics" % otel4sVersion

  // Testing
  val munit           = "org.scalameta" %% "munit"             % "1.3.7" % Test
  val munitCatsEffect = "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test
  val catsEffectTestkit =
    "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test
  val otel4sOteljavaTestkit =
    "org.typelevel" %% "otel4s-oteljava-testkit" % otel4sVersion % Test
}
