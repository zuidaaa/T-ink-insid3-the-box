package box.tink.hybrid.backend

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RedirectHopPolicyTest {
  private val publicOnly: (String) -> List<InetAddress> = {
    listOf(InetAddress.getByName("1.1.1.1"))
  }

  @Test
  fun publicOriginCannotRedirectOntoLoopbackOrLan() {
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("api.openai.com", "http", "127.0.0.1", publicOnly),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("generativelanguage.googleapis.com", "https", "192.168.1.10", publicOnly),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("huggingface.co", "http", "169.254.169.254", publicOnly),
    )
  }

  @Test
  fun publicOriginCannotRedirectOntoUnspecifiedTrailingDotOrResolvedLocalHosts() {
    val localLiterals =
      listOf("0.0.0.0", "::", "0", "localhost.", "127.0.0.1.", "printer.local.", "[::]")
    localLiterals.forEach { hop ->
      assertEquals(
        hop,
        RedirectHopPolicy.LOCAL_REDIRECT,
        RedirectHopPolicy.check("api.openai.com", "https", hop, publicOnly),
      )
    }

    val resolvesToLoopback: (String) -> List<InetAddress> = { host ->
      if (host == "rebind.example") {
        listOf(InetAddress.getByName("127.0.0.1"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("api.openai.com", "https", "rebind.example", resolvesToLoopback),
    )

    val resolvesToLan: (String) -> List<InetAddress> = { host ->
      if (host == "nas.example") {
        listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("10.0.0.8"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("huggingface.co", "https", "nas.example", resolvesToLan),
    )
  }

  @Test
  fun lanOriginMayStayOnTheLan() {
    assertNull(RedirectHopPolicy.check("192.168.1.10", "http", "192.168.1.20", publicOnly))
    assertNull(RedirectHopPolicy.check("localhost", "http", "127.0.0.1", publicOnly))
    assertNull(RedirectHopPolicy.check("localhost.", "http", "0.0.0.0", publicOnly))
  }

  @Test
  fun publicHttpsRedirectStaysPublic() {
    assertNull(RedirectHopPolicy.check("huggingface.co", "https", "cdn.example.com", publicOnly))
    assertEquals(
      "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt.",
      RedirectHopPolicy.check("huggingface.co", "http", "cdn.example.com", publicOnly),
    )
  }

  @Test
  fun publicOriginStaysPublicWhenItsDnsLaterReturnsLocalAddresses() {
    var originLookups = 0
    val flippingOrigin: (String) -> List<InetAddress> = { host ->
      if (host == "attacker.example") {
        originLookups += 1
        if (originLookups > 1) {
          listOf(InetAddress.getByName("127.0.0.1"))
        } else {
          publicOnly(host)
        }
      } else {
        publicOnly(host)
      }
    }
    assertNull(
      RedirectHopPolicy.check(
        "attacker.example",
        "https",
        "attacker.example",
        flippingOrigin,
        firstHop = true,
      ),
    )
    // The interceptor records first-hop locality with its own lookup. The first
    // answer is public, and the later hop sees the rebound local address.
    flippingOrigin("attacker.example")
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check(
        "attacker.example",
        "https",
        "attacker.example",
        flippingOrigin,
        firstHop = false,
        firstHopWasLocal = false,
      ),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("attacker.example", "http", "127.0.0.1", flippingOrigin),
    )
  }

  @Test
  fun mixedPublicAndPrivateOriginRecordsDoNotAuthorizeLocalRedirects() {
    val mixedOrigin: (String) -> List<InetAddress> = { host ->
      if (host == "mixed.example") {
        listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("192.168.1.10"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("mixed.example", "https", "192.168.1.10", mixedOrigin),
    )
    assertTrue(RedirectHopPolicy.isLocalHop("mixed.example", mixedOrigin))
    assertFalse(RedirectHopPolicy.isExclusivelyLocalHop("mixed.example", mixedOrigin))
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check(
        "mixed.example",
        "https",
        "mixed.example",
        mixedOrigin,
        firstHop = false,
        firstHopWasLocal = RedirectHopPolicy.isExclusivelyLocalHop("mixed.example", mixedOrigin),
      ),
    )
  }

  @Test
  fun firstHopHttpsHostnameMayResolveToLanOrLoopback() {
    val resolvesToLan: (String) -> List<InetAddress> = { host ->
      if (host == "nas.example") {
        listOf(InetAddress.getByName("10.0.0.8"))
      } else {
        publicOnly(host)
      }
    }
    assertNull(
      RedirectHopPolicy.check(
        "nas.example",
        "https",
        "nas.example",
        resolvesToLan,
        firstHop = true,
      ),
    )

    val resolvesToLoopback: (String) -> List<InetAddress> = { host ->
      if (host == "llm.internal") {
        listOf(InetAddress.getByName("127.0.0.1"))
      } else {
        publicOnly(host)
      }
    }
    assertNull(
      RedirectHopPolicy.check(
        "llm.internal",
        "https",
        "llm.internal",
        resolvesToLoopback,
        firstHop = true,
      ),
    )
  }

  @Test
  fun firstHopCleartextHostnameIsStillRejectedEvenIfDnsReturnsAPrivateAddress() {
    val resolvesToLan: (String) -> List<InetAddress> = { host ->
      if (host == "nas.example") {
        listOf(InetAddress.getByName("10.0.0.8"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt.",
      RedirectHopPolicy.check(
        "nas.example",
        "http",
        "nas.example",
        resolvesToLan,
        firstHop = true,
      ),
    )
  }

  @Test
  fun laterHopFromHttpsLanHostnameStillCannotReachAnotherLocalHost() {
    val resolvesToLan: (String) -> List<InetAddress> = { host ->
      if (host == "nas.example") {
        listOf(InetAddress.getByName("10.0.0.8"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("nas.example", "https", "192.168.1.10", resolvesToLan),
    )
    assertNull(
      RedirectHopPolicy.check(
        "nas.example",
        "https",
        "nas.example",
        resolvesToLan,
        firstHopWasLocal = true,
      ),
    )
    assertNull(
      RedirectHopPolicy.check(
        "nas.example",
        "https",
        "nas.example.",
        resolvesToLan,
        firstHopWasLocal = true,
      ),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("nas.example", "https", "nas.example", resolvesToLan),
    )
  }

  @Test
  fun cleartextHostnameIsRejectedEvenIfDnsReturnsAPrivateAddress() {
    val resolvesToLan: (String) -> List<InetAddress> = { host ->
      if (host == "nas.example") {
        listOf(InetAddress.getByName("10.0.0.8"))
      } else {
        publicOnly(host)
      }
    }
    assertEquals(
      "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt.",
      RedirectHopPolicy.check("192.168.1.10", "http", "nas.example", resolvesToLan),
    )
  }
}
