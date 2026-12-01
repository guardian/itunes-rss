import com.typesafe.sbt.packager.archetypes.systemloader.ServerLoader.Systemd
import scala.sys.process._

organization  := "com.gu"
description   := "podcasts RSS feed"

ThisBuild / scalaVersion := "2.13.18"
scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")
routesGenerator := InjectedRoutesGenerator

val awsSdkVersion = "2.55.11"
val jacksonVersion = "2.21.8"
val circeVersion = "0.14.16"
val logbackVersion = "1.6.6"
val requestLoggingVersion = "0.1.1"
val capiModelsJsonVersion = "53.0.0"
val scalaTestVersion = "3.2.19"
// content-api-models-json still selects vulnerable Jawn; circe-optics is versioned separately.
val circeOverrides = Seq(
  "circe-core", "circe-generic", "circe-parser", "circe-jawn", "circe-numbers"
).map("io.circe" %% _ % circeVersion)

lazy val smoke = Project("smoke", file("smoke"))
  .settings(
    Compile / run / fork := true,
    Compile / unmanagedResources += (LocalRootProject / baseDirectory).value / "test" / "resources" / "itunes-capi-episode-number.json",
    libraryDependencies ++= Seq(
      "com.gu" %% "content-api-models-json" % capiModelsJsonVersion,
      "io.circe" %% "circe-parser" % circeVersion,
      "org.scalatest" %% "scalatest" % scalaTestVersion % Test
    ),
    dependencyOverrides ++= circeOverrides
  )

val root = Project("podcasts-rss", file("."))
  .enablePlugins(PlayScala, JavaServerAppPackaging, SystemdPlugin, BuildInfoPlugin)
  .settings(
    libraryDependencies ++= Seq(
      "org.jsoup" % "jsoup" % "1.23.2",
      "com.gu" %% "content-api-client" % "51.0.0",
      "com.squareup.okhttp3" % "okhttp" % "4.12.0", // SNYK-JAVA-ORGJETBRAINSKOTLIN-2393744, SNYK-JAVA-COMSQUAREUPOKIO-5820002
      "software.amazon.awssdk" % "secretsmanager" % awsSdkVersion, // SNYK-JAVA-IONETTY-1042268
      "software.amazon.awssdk" % "ssm" % awsSdkVersion, // SNYK-JAVA-IONETTY-1042268
      "org.scalactic" %% "scalactic" % scalaTestVersion,
      "org.scalatest" %% "scalatest" % scalaTestVersion % "test",
      "org.playframework" %% "play-test" % play.core.PlayVersion.current % "test",
      "net.logstash.logback" % "logstash-logback-encoder" % "7.4",
      "com.gu" %% "content-api-models-json" % capiModelsJsonVersion % "test", // keeping in line with imports from content-api-client
      "com.gu" %% "simple-configuration-core" % "15.0.0",
      "com.gu.play-secret-rotation" %% "play-v30" % "21.1.0",
      "com.gu.play-secret-rotation" %% "aws-parameterstore-sdk-v2" % "21.1.0",
      "com.gu" %% "requestlogging" % requestLoggingVersion,
      "com.gu" %% "requestlogging-testkit" % requestLoggingVersion % "test",
      //AWS SDK v2 clients
      "software.amazon.awssdk" % "url-connection-client" % awsSdkVersion, //only used at startup. For operations we use akka http client
      "joda-time" % "joda-time" % "2.12.7"
    ),
    maintainer := "Guardian Content Platforms <content-platforms.dev@theguardian.com>",
    version := "1.0",
    Debian / serverLoading := Some (Systemd),
    daemonUser := "content-api",
    daemonGroup := "content-api",
    linuxPackageMappings += packageTemplateMapping(s"/var/run/${name.value}")() withUser (daemonUser.value) withGroup (daemonGroup.value),
    Test / testOptions += Tests.Argument(
      TestFrameworks.ScalaTest,
      "-u", sys.env.getOrElse("SBT_JUNIT_OUTPUT", "junit"),
      "-o"
    )
)

def commitId(): String = try {
  "git rev-parse HEAD".!!.trim
} catch {
  case _: Exception => "unknown"
}

buildInfoKeys := Seq[BuildInfoKey](
  name,
  "gitCommitId" -> commitId()
)
buildInfoPackage := "app"

Universal / packageName := normalizedName.value

dependencyOverrides ++= Seq(
  "ch.qos.logback" % "logback-core" % logbackVersion,
  "ch.qos.logback" % "logback-classic" % logbackVersion,
  "com.google.guava" % "guava" % "33.7.2-jre", // CVE-2026-102554; avoid a Play migration solely for Guava.
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-cbor" % jacksonVersion,
  "com.fasterxml.jackson.datatype" % "jackson-datatype-jdk8" % jacksonVersion,
  "com.fasterxml.jackson.datatype" % "jackson-datatype-jsr310" % jacksonVersion,
  "com.fasterxml.jackson.module" % "jackson-module-parameter-names" % jacksonVersion,
  "com.fasterxml.jackson.module" %% "jackson-module-scala" % jacksonVersion,
  "com.fasterxml.jackson.core" % "jackson-core" % jacksonVersion,
  "com.fasterxml.jackson.core" % "jackson-annotations" % "2.21", // Minor-only version since Jackson 2.20, per the BOM.
  "com.fasterxml.jackson.core" % "jackson-databind" % jacksonVersion
) ++ circeOverrides

excludeDependencies ++= Seq(
  ExclusionRule("software.amazon.awssdk", "apache-client")
)
