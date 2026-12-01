package smoke

import org.scalatest.funsuite.AnyFunSuite

class FeedSpec extends AnyFunSuite {
  private def rss(items: String): String = s"<rss><channel>$items</channel></rss>"

  private def item(guid: String, url: String): String =
    s"""<item><guid>$guid</guid><enclosure url="$url"/></item>"""

  test("accepts the exact episode and enclosure on one RSS item") {
    Feed.assertEpisode(rss(item("other-episode", "https://example.test/other.mp3") +
      item(Feed.ExpectedGuid, Feed.ExpectedEnclosure)))
  }

  test("rejects the expected GUID with a different enclosure") {
    intercept[IllegalArgumentException] {
      Feed.assertEpisode(rss(item(Feed.ExpectedGuid, s"${Feed.ExpectedEnclosure}.different")))
    }
  }

  test("rejects a GUID and enclosure split across different items") {
    intercept[IllegalArgumentException] {
      Feed.assertEpisode(rss(item(Feed.ExpectedGuid, "https://example.test/other.mp3") +
        item("other-episode", Feed.ExpectedEnclosure)))
    }
  }
}
