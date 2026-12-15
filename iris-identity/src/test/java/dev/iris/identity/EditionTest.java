package dev.iris.identity;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class EditionTest {
  @Test
  void communityEditionSupportsLiteAndDisablesEnterpriseFlags() {
    assertEquals(Edition.LITE, Edition.parse(null));
    assertEquals(Edition.LITE, Edition.parse(""));
    assertEquals(Edition.LITE, Edition.parse("  "));
    assertEquals(Edition.LITE, Edition.parse("lite"));
    assertTrue(Edition.LITE.isCommunity());
    assertFalse(Edition.multiTenantEnabled());
    assertFalse(Edition.organizationEnabled());
    assertTrue(Edition.features().path("community").asBoolean());
    assertFalse(Edition.features().path("multi_tenant").asBoolean());
    assertFalse(Edition.features().path("organization").asBoolean());
    assertFalse(Edition.features().path("oidc").asBoolean());
  }

  @Test
  void rejectsEnterpriseAndUnknownEditionsInCommunityBuild() {
    for (String unsupported : new String[] {"enterprise", "saas", "unknown"}) {
      var ex = assertThrows(IllegalArgumentException.class, () -> Edition.parse(unsupported));
      assertTrue(ex.getMessage().startsWith("IRIS_EDITION"));
    }
  }
}
