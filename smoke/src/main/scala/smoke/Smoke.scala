package smoke

import java.io.{ IOException, RandomAccessFile }
import java.net.{ InetAddress, ProxySelector, ServerSocket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ ExecutionException, TimeoutException }
import java.util.concurrent.TimeUnit.{ MILLISECONDS, SECONDS }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using
import scala.util.control.NonFatal

object Smoke {
  private val Launcher = "usr/share/podcasts-rss/bin/podcasts-rss"
  private val SystemPath = "/usr/bin:/bin"
  private lazy val http = HttpClient.newBuilder()
    .proxy(ProxySelector.of(null))
    .followRedirects(HttpClient.Redirect.NEVER)
    .version(HttpClient.Version.HTTP_1_1)
    .build()

  def main(args: Array[String]): Unit = {
    val usage = "Usage: smoke/run PACKAGE.deb or sbt 'smoke/runMain smoke.Smoke /absolute/path/to/package.deb'"
    require(args.length <= 1, usage)
    val packagePath = args.headOption.orElse(sys.env.get("ITUNES_RSS_SMOKE_PACKAGE"))
      .getOrElse(throw new IllegalArgumentException(usage))
    require(scala.util.Properties.isLinux, "The packaged RSS smoke requires Linux")
    require(Runtime.version().feature() == 11, "The packaged RSS smoke requires Java 11")
    val artifact = Path.of(packagePath).normalize()
    require(artifact.isAbsolute, "Pass an absolute path to the Debian package")
    require(Files.isRegularFile(artifact) && Files.isReadable(artifact), s"Debian package is missing or unreadable: $artifact")

    val summary = Using.Manager { use =>
      val work = Files.createTempDirectory("podcasts-rss-smoke-")
      use(new AutoCloseable {
        override def close(): Unit = Using.resource(Files.walk(work)) { paths =>
          paths.iterator().asScala.toVector.reverseIterator.foreach(Files.delete)
        }
      })
      val appLog = work.resolve("app.log")
      val extractLog = work.resolve("extract.log")
      var stubs = List.empty[Dependencies.Stub]
      var feed = Option.empty[Response]
      try {
        val launcher = phase("package extraction") {
          extract(artifact, work, extractLog)
        }
        val (capi, ssm, port) = phase("dependency setup") {
          val capi = use(Dependencies.capi())
          stubs = stubs :+ capi
          val ssm = use(Dependencies.ssm())
          stubs = stubs :+ ssm
          val port = Using.resource(new ServerSocket(0, 1, InetAddress.getByName(Dependencies.Host)))(_.getLocalPort)
          (capi, ssm, port)
        }
        val base = s"http://${Dependencies.Host}:$port"
        phase("application startup") {
          val app = use(launch(launcher, work, appLog, port, capi.url, ssm.url))
          awaitHealth(app.process, base)
        }
        phase("feed assertion") {
          val response = get(s"$base/${Dependencies.Tag}/podcast.xml", 10000)
          feed = Some(response)
          require(response.status == 200, s"Expected feed HTTP 200, got ${response.status}")
          Feed.assertEpisode(response.body)
          require(capi.wasRead && ssm.wasRead, "The packaged process must read both the CAPI fixture and the Play signing parameter")
          require(!stubs.exists(_.hasRejections), "A dependency stub received an unexpected request")
        }
      } catch {
        case NonFatal(e) =>
          printLog("dpkg-deb", extractLog)
          printLog("application", appLog)
          stubs.foreach(stub => Console.err.println(stub.summary))
          feed.foreach(r => Console.err.println(s"Feed HTTP ${r.status} (excerpt):\n${Dependencies.redact(r.body).take(1500)}"))
          throw e
      }
      stubs.map(_.summary).mkString("; ")
    }.get
    println(s"Packaged RSS smoke passed: $summary")
  }

  private def phase[A](label: String)(body: => A): A =
    try body
    catch {
      case NonFatal(e) =>
        val detail = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        throw new IllegalStateException(s"$label failed: ${Dependencies.redact(detail)}")
    }

  private def extract(artifact: Path, work: Path, log: Path): Path = {
    val tool = Seq("/usr/bin/dpkg-deb", "/bin/dpkg-deb").map(Path.of(_)).find(Files.isExecutable(_))
      .getOrElse(sys.error("dpkg-deb is required (install dpkg)"))
    val destination = Files.createDirectory(work.resolve("package"))
    val launcher = destination.resolve(Launcher)
    val builder = child(Seq(tool.toString, "-x", artifact.toString, destination.toString), work, log)
    Using.resource(new RunningProcess(builder.start())) { extraction =>
      require(extraction.process.waitFor(60, SECONDS), "dpkg-deb -x timed out after 60s")
      require(extraction.process.exitValue() == 0, s"dpkg-deb -x exited ${extraction.process.exitValue()}")
    }
    require(Files.isRegularFile(launcher) && Files.isExecutable(launcher), s"Package is missing executable launcher $Launcher")
    launcher
  }

  private def child(command: Seq[String], work: Path, log: Path): ProcessBuilder = {
    val builder = new ProcessBuilder(command.asJava).directory(work.toFile)
      .redirectErrorStream(true).redirectOutput(log.toFile)
    val env = builder.environment()
    env.clear()
    env.put("PATH", SystemPath)
    env.put("HOME", work.toString)
    env.put("LANG", "C.UTF-8")
    builder
  }

  private def launch(launcher: Path, work: Path, log: Path, port: Int, capi: String, ssm: String): RunningProcess = {
    val builder = child(Seq(
      launcher.toString,
      s"-Dhttp.address=${Dependencies.Host}",
      s"-Dhttp.port=$port",
      s"-Duser.home=$work",
      s"-Dcapi.baseUrl=$capi",
      // Refuse non-loopback requests if the CAPI or AWS endpoint override is ever ignored.
      "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1",
      "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=1",
      "-Dhttp.nonProxyHosts=127.0.0.1"), work, log)
    builder.environment().putAll(Map(
      "JAVA_HOME" -> System.getProperty("java.home"),
      "API_KEY" -> Dependencies.ApiKey,
      "FASTLY_SALT" -> Dependencies.FastlySalt,
      "AWS_ACCESS_KEY_ID" -> Dependencies.AccessKey,
      "AWS_SECRET_ACCESS_KEY" -> Dependencies.AwsSecret,
      "AWS_REGION" -> "eu-west-1",
      "AWS_EC2_METADATA_DISABLED" -> "true",
      "AWS_ENDPOINT_URL" -> ssm).asJava)
    new RunningProcess(builder.start())
  }

  private final class RunningProcess(val process: Process) extends AutoCloseable {
    override def close(): Unit = if (process.isAlive) {
      val descendants = Using.resource(process.descendants())(_.iterator().asScala.toVector)
      descendants.reverseIterator.foreach(_.destroy())
      process.destroy()
      try {
        if (!process.waitFor(5, SECONDS)) {
          process.destroyForcibly()
          require(process.waitFor(5, SECONDS), "Could not stop child process")
        }
      } finally {
        descendants.reverseIterator.filter(_.isAlive).foreach(_.destroyForcibly())
        if (process.isAlive) process.destroyForcibly()
      }
    }
  }

  private def awaitHealth(process: Process, base: String): Unit = {
    println("Waiting for packaged Play /healthcheck")
    val deadline = 60.seconds.fromNow
    def checkAlive(): Unit =
      if (!process.isAlive) sys.error(s"Packaged launcher exited ${process.exitValue()} before readiness")

    var ready = false
    while (!ready && deadline.hasTimeLeft()) {
      checkAlive()
      val timeout = math.max(1L, math.min(1000L, deadline.timeLeft.toMillis)).toInt
      val response = try Some(get(s"$base/healthcheck", timeout))
      catch { case _: IOException => None }
      checkAlive()
      response match {
        case Some(Response(200, "OK")) => ready = true
        case Some(r) => sys.error(s"Unexpected /healthcheck response: HTTP ${r.status}, ${Dependencies.redact(r.body).take(200)}")
        case None => Thread.sleep(math.max(0L, math.min(250L, deadline.timeLeft.toMillis)))
      }
    }
    require(ready, "Timed out after 60s waiting for /healthcheck")
  }

  private case class Response(status: Int, body: String)

  private def get(url: String, timeoutMillis: Int): Response = {
    val request = HttpRequest.newBuilder(URI.create(url)).build()
    val pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString(UTF_8))
    try {
      val response = pending.get(timeoutMillis.toLong, MILLISECONDS)
      Response(response.statusCode(), response.body())
    } catch {
      case _: TimeoutException => throw new IOException(s"GET $url timed out after ${timeoutMillis}ms")
      case e: ExecutionException => throw e.getCause
    } finally pending.cancel(true)
  }

  private def printLog(name: String, log: Path): Unit =
    if (Files.isRegularFile(log)) Using.resource(new RandomAccessFile(log.toFile, "r")) { file =>
      val size = file.length()
      val tail = new Array[Byte](math.min(size, 12000L).toInt)
      file.seek(size - tail.length)
      file.readFully(tail)
      if (tail.nonEmpty) Console.err.println(s"--- $name log (tail) ---\n${Dependencies.redact(new String(tail, UTF_8))}")
    }
}
