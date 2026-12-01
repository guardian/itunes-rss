package smoke

import com.gu.contentapi.client.model.v1.ItemResponse
import com.gu.contentapi.json.CirceDecoders.itemResponseDecoder
import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import io.circe.parser.{ decode, parse }
import org.apache.thrift.protocol.TCompactProtocol
import org.apache.thrift.transport.TIOStreamTransport

import java.io.ByteArrayOutputStream
import java.net.{ InetSocketAddress, URI, URLDecoder }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import scala.util.{ Try, Using }

private[smoke] object Dependencies {
  val Host = "127.0.0.1"
  val Tag = "technology/series/blackbox"
  val ApiKey = "smoke-capi-key"
  val FastlySalt = "smoke-fastly-salt"
  val AccessKey = "smoke-aws-access-key"
  val AwsSecret = "smoke-aws-secret-key"
  private val PlaySecret = "smoke-synthetic-play-signing-secret-not-for-production"
  private val Parameter = "/ANY/content-api/podcasts-rss/play-secret"
  private val SsmTarget = "AmazonSSM.GetParameters"

  def redact(text: String): String =
    Seq(ApiKey, FastlySalt, AccessKey, AwsSecret, PlaySecret).foldLeft(text)((value, secret) => value.replace(secret, "[redacted]"))

  private def capiBody(): Array[Byte] = {
    val resource = "/itunes-capi-episode-number.json"
    val stream = Option(getClass.getResourceAsStream(resource)).getOrElse(sys.error(s"Missing CAPI fixture $resource"))
    val fixture = Using.resource(stream) { in =>
      new String(in.readAllBytes(), UTF_8)
    }
    val page = parse(fixture).flatMap(_.hcursor.get[ItemResponse]("response")).fold(throw _, identity)
    // Use the original episodes, but present a consistent single page for the real client.
    val results = page.results.toSeq.flatten
    val response = page.copy(total = Some(results.size), pageSize = Some(100), pages = Some(1), currentPage = Some(1))
    val bytes = new ByteArrayOutputStream()
    response.write(new TCompactProtocol(new TIOStreamTransport(bytes)))
    bytes.toByteArray
  }

  def matchesCapi(method: String, uri: URI): Boolean =
    method == "GET" && uri.getRawPath == s"/$Tag" && Try {
      val pairs = Option(uri.getRawQuery).toList.flatMap(_.split("&")).map { pair =>
        val parts = pair.split("=", 2)
        URLDecoder.decode(parts(0), UTF_8) -> URLDecoder.decode(parts.lift(1).getOrElse(""), UTF_8)
      }
      val params = pairs.groupMap(_._1)(_._2)
      def value(name: String): Option[String] = params.get(name).collect { case List(single) => single }
      def includes(name: String, field: String): Boolean = value(name).exists(_.split(",").contains(field))
      val validPageSize = params.get("page-size").forall {
        case List(size) => size.toIntOption.exists(_ > 0)
        case _ => false
      }

      value("api-key").contains(ApiKey) &&
        value("format").contains("thrift") &&
        value("page").contains("1") &&
        validPageSize &&
        value("show-blocks").contains("main") &&
        includes("show-elements", "audio") &&
        includes("show-fields", "internalComposerCode")
    }.getOrElse(false)

  private case class ParameterRequest(names: List[String], withDecryption: Boolean)
  private implicit val parameterRequestDecoder: io.circe.Decoder[ParameterRequest] =
    io.circe.Decoder.forProduct2("Names", "WithDecryption")(ParameterRequest.apply)

  private def matchesSsm(exchange: HttpExchange): Boolean =
    exchange.getRequestMethod == "POST" && exchange.getRequestURI.toString == "/" &&
      exchange.getRequestHeaders.getFirst("X-Amz-Target") == SsmTarget &&
      decode[ParameterRequest](new String(exchange.getRequestBody.readNBytes(4096), UTF_8)).contains(
        ParameterRequest(List(Parameter), withDecryption = true))

  private val ssmBody = s"""{"Parameters":[{"Name":"$Parameter","Type":"SecureString","Value":"$PlaySecret","Version":1,"LastModifiedDate":1700000000}],"InvalidParameters":[]}""".getBytes(UTF_8)

  final class Stub private[Dependencies] (server: HttpServer, name: String, accepted: AtomicInteger, rejected: AtomicInteger)
    extends AutoCloseable {
    val url = s"http://$Host:${server.getAddress.getPort}"
    def wasRead: Boolean = accepted.get() > 0
    def hasRejections: Boolean = rejected.get() > 0
    def summary: String = s"$name: ${accepted.get()} matched, ${rejected.get()} rejected"
    override def close(): Unit = server.stop(0)
  }

  def capi(): Stub = serve(s"CAPI GET /$Tag (page 1)", "application/x-thrift", capiBody(),
    exchange => matchesCapi(exchange.getRequestMethod, exchange.getRequestURI))

  def ssm(): Stub = serve("SSM GetParameters", "application/x-amz-json-1.1", ssmBody, matchesSsm)

  private def serve(name: String, contentType: String, response: Array[Byte], matches: HttpExchange => Boolean): Stub = {
    val accepted = new AtomicInteger()
    val rejected = new AtomicInteger()
    val server = HttpServer.create(new InetSocketAddress(Host, 0), 0)
    try {
      server.createContext("/", exchange =>
        try {
          if (matches(exchange)) {
            accepted.incrementAndGet()
            exchange.getResponseHeaders.set("Content-Type", contentType)
            exchange.sendResponseHeaders(200, response.length)
            exchange.getResponseBody.write(response)
          } else {
            rejected.incrementAndGet()
            exchange.sendResponseHeaders(404, -1)
          }
        } finally exchange.close())
      server.start()
      new Stub(server, name, accepted, rejected)
    } catch {
      case e: Exception =>
        server.stop(0)
        throw e
    }
  }
}
