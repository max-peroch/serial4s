import sbt._

object Dependencies {

  private val catsEffectVersion = "3.7.1"
  private val fs2Version        = "3.16.0"

  // Effects & streaming
  val catsEffect = "org.typelevel" %% "cats-effect" % catsEffectVersion
  val fs2Io      = "co.fs2"        %% "fs2-io"      % fs2Version

  // Testing
  val munit           = "org.scalameta" %% "munit"             % "1.3.6" % Test
  val munitCatsEffect = "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test
  val catsEffectTestkit =
    "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test
}
