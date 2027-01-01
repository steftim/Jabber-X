package jabberx.core

import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.util.PacketParserUtils
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], manifest = org.robolectric.annotation.Config.NONE)
class JingleTest {
  private fun element(inner: String) = parse("<jingle xmlns='${Jingle.NS}' action='session-initiate' sid='1'>$inner</jingle>")
  private fun plain(e: StandardExtensionElement): String = e.text
  private fun lines(sdp: String) = sdp.split("\r\n").filter { it.startsWith("a=") }.map { it.drop(2) }.toSet()

  @Test fun offerSurvivesTheWay() {
    val sdp = Jingle.sdp(element(Jingle.contents(OFFER, true)), true, null, ::plain)
    val before = lines(OFFER)
    val after = lines(sdp)
    for (l in listOf("rtpmap:111 opus/48000/2", "fmtp:111 minptime=10;useinbandfec=1", "rtcp-fb:111 transport-cc", "rtcp-fb:96 nack pli", "rtcp-fb:96 ccm fir", "fingerprint:sha-256 $PRINT", "setup:actpass",
      "ice-ufrag:abcd", "mid:0", "mid:1", "group:BUNDLE 0 1", "rtcp-mux", "sendrecv", "ssrc-group:FID 1 2", "ssrc:1 cname:x", "extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level", "fmtp:97 apt=96")) {
      assertTrue(l, l in before); assertTrue("$l\n$sdp", l in after)
    }
    assertTrue(sdp, "m=video 9 UDP/TLS/RTP/SAVPF 96 97\r\n" in sdp)
    assertEquals(listOf("0" to "audio", "1" to "video"), Jingle.names(sdp))
  }

  @Test fun signalNamesItsDeviceAndMedia() {
    val s = CallSignal.read(parse("<proceed xmlns='${Jingle.MESSAGE}' id='7'><device xmlns='${Jingle.SEALED_DTLS}' id='42'/><description xmlns='${Jingle.RTP}' media='audio'/></proceed>"), "b@c/d", false)!!
    assertEquals("proceed 7 42 [audio]", "${s.action} ${s.sid} ${s.device} ${s.media}")
    assertNull(CallSignal.read(parse("<proceed xmlns='${Jingle.MESSAGE}'/>"), "b@c/d", false))
  }

  @Test fun directionsDependOnTheSide() {
    val sent = Jingle.contents(OFFER.replace("a=sendrecv", "a=sendonly"), true)
    assertTrue("senders='initiator'" in sent)
    assertTrue("sendonly" in lines(Jingle.sdp(element(sent), true, null, ::plain)))
    val answer = Jingle.contents(ANSWER.replace("a=sendrecv", "a=recvonly"), false)
    assertTrue("senders='initiator'" in answer)
    assertTrue("recvonly" in lines(Jingle.sdp(element(answer), false, listOf("0" to "audio"), ::plain)))
  }

  @Test fun refusedMediaKeepsItsPlace() {
    val sdp = Jingle.sdp(element(Jingle.contents(ANSWER, false)), false, listOf("0" to "audio", "1" to "video"), ::plain)
    assertEquals(listOf("0" to "audio", "1" to "video"), Jingle.names(sdp))
    assertTrue("m=video 0 " in sdp)
  }

  @Test fun candidates() {
    val sent = element(Jingle.candidate("0", CANDIDATE, "abcd", "password")!!)
    val c = Jingle.candidates(sent).single()
    assertEquals("0", c.name)
    assertEquals("candidate:1 1 udp 2122260223 192.0.2.1 50000 typ srflx raddr 10.0.0.1 rport 50001 generation 0 ufrag abcd", c.line)
    assertNull(Jingle.candidate("0", CANDIDATE.replace("udp", "tcp"), "abcd", "password"))
    assertEquals("abcd" to "password", Jingle.credentials(sent))
  }

  @Test fun foreignLinesAreRefused() {
    val good = Jingle.contents(OFFER, true)
    for (bad in listOf(good.replace("name='opus'", "name='opus&#10;a=evil'"), good.replace("ufrag='abcd'", "ufrag='ab&#13;cd'"), good.replace("value='10'", "value='10&#10;a=evil'"), good.replace("<fingerprint", "<other").replace("</fingerprint", "</other")))
      try { Jingle.sdp(element(bad), true, null, ::plain); fail() } catch (_: Jingle.Malformed) {}
  }

  companion object {
    fun parse(xml: String): StandardExtensionElement = StandardExtensionElementProvider.INSTANCE.parse(PacketParserUtils.getParserFor(xml))
    const val PRINT = "AA:BB:CC:DD"
    const val CANDIDATE = "candidate:1 1 udp 2122260223 192.0.2.1 50000 typ srflx raddr 10.0.0.1 rport 50001 generation 0"
    private fun media(kind: String, mid: Int, setup: String, formats: String, lines: String) = ("m=$kind 9 UDP/TLS/RTP/SAVPF $formats\nc=IN IP4 0.0.0.0\na=rtcp:9 IN IP4 0.0.0.0\na=ice-ufrag:abcd\na=ice-pwd:password\na=ice-options:trickle renomination\n" +
      "a=fingerprint:sha-256 $PRINT\na=setup:$setup\na=mid:$mid\na=sendrecv\na=rtcp-mux\n$lines\n")
    private const val AUDIO = "a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level\na=rtpmap:111 opus/48000/2\na=rtcp-fb:111 transport-cc\na=fmtp:111 minptime=10;useinbandfec=1"
    private const val HEAD = "v=0\no=- 1 2 IN IP4 127.0.0.1\ns=-\nt=0 0\n"
    val OFFER = (HEAD + "a=group:BUNDLE 0 1\n" + media("audio", 0, "actpass", "111", AUDIO) + media("video", 1, "actpass", "96 97",
      "a=rtpmap:96 VP8/90000\na=rtcp-fb:96 nack pli\na=rtcp-fb:96 ccm fir\na=rtpmap:97 rtx/90000\na=fmtp:97 apt=96\na=ssrc-group:FID 1 2\na=ssrc:1 cname:x\na=ssrc:2 cname:x")).replace("\n", "\r\n")
    val ANSWER = (HEAD + "a=group:BUNDLE 0\n" + media("audio", 0, "active", "111", AUDIO)).replace("\n", "\r\n")
  }
}
