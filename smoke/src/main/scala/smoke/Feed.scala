package smoke

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathFactory
import org.xml.sax.InputSource

private[smoke] object Feed {
  // Black Box episode 6 ("Shut it down") in itunes-capi-episode-number.json, with its Acast prefix.
  val ExpectedGuid = "65f976f48f08225b69fa0b47"
  val ExpectedEnclosure = "https://flex.acast.com/audio.guim.co.uk/2024/03/20-72360-BB_ep6_shut.mp3"

  def assertEpisode(xml: String): Unit = {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    val doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)))
    val xpath = XPathFactory.newInstance().newXPath()
    val items = "/rss/channel/item"
    val episode = s"$items[guid='$ExpectedGuid']"
    val matches = xpath.evaluate(s"count($episode[enclosure/@url='$ExpectedEnclosure'])", doc)
    if (matches == "0") {
      val actual = xpath.evaluate(s"string($episode/enclosure/@url)", doc).take(300)
      val count = xpath.evaluate(s"count($items)", doc)
      val detail = if (actual.isEmpty) s"No enclosure found for that GUID among $count RSS items" else s"Enclosure for that GUID was '$actual'"
      throw new IllegalArgumentException(
        s"Expected episode GUID '$ExpectedGuid' and enclosure '$ExpectedEnclosure' on the same RSS item. $detail")
    }
  }
}
