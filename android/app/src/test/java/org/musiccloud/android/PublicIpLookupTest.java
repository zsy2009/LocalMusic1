package org.musiccloud.android;

import static org.junit.Assert.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PublicIpLookupTest {
    @Test public void validatesFamiliesAndRejectsProviderErrors() {
        assertEquals("1.1.1.1", PublicIpLookup.address(" 1.1.1.1\n", false));
        assertEquals("2606:4700:4700::1111", PublicIpLookup.address("2606:4700:4700::1111", true));
        assertEquals("", PublicIpLookup.address("1.1.1.1", true));
        assertEquals("", PublicIpLookup.address("192.168.0.1", false));
        assertEquals("", PublicIpLookup.address("<html>error</html>", false));
    }

    @Test public void partialResultKeepsAddressAndEnforcesCooldown() {
        var result = new PublicIpLookup.Result("", PublicIpLookup.describe("2606:4700:4700::1111",
                MusicCloudApi.json("region", "测试地区", "isp", "测试运营商")), 1000);
        assertEquals("2606:4700:4700::1111", result.summary());
        assertTrue(result.details().contains("测试运营商"));
        assertTrue(result.details().contains("测试地区"));
        assertEquals(1, result.remaining(900999));
        assertEquals(0, result.remaining(901000));
        assertEquals(0, result.remaining(999));
        assertEquals(60000, new PublicIpLookup.Result("", "", 1000).remaining(1000));
    }
}
