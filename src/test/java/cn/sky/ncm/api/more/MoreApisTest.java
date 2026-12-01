package cn.sky.ncm.api.more;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import cn.sky.ncm.api.ApiRegistry;
import cn.sky.ncm.client.NcmClient;
import cn.sky.ncm.client.NcmHttp;
import cn.sky.ncm.gateway.AdminOperationPolicy;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MoreApisTest {

    @Test
    void fileRelaysAreDisabledAndDirectCloudOperationsRequireAnAdministrator() {
        var registry = new ApiRegistry();
        for (String name : Set.of("cloud", "voice_upload", "avatar_upload", "playlist_cover_update")) {
            var api = registry.find(name).orElseThrow();
            assertTrue(api.disabled(), name);
            assertFalse(api.executable(), name);
        }
        var direct = new UploadApis(mock(NcmClient.class), mock(NcmHttp.class)).names();
        assertEquals(Set.of("cloud_import", "cloud_upload_token", "cloud_upload_complete"), direct);
        for (String name : direct) {
            var api = registry.find(name).orElseThrow();
            assertTrue(api.executable(), name);
            assertTrue(AdminOperationPolicy.adminOnly(api), name);
        }
    }

    @Test
    void artistInitial() {
        assertEquals(65L, SimpleApis.artistInitial("a"));
        assertNull(SimpleApis.artistInitial(null));
        assertEquals("", SimpleApis.artistInitial(""));
        assertEquals("1", SimpleApis.artistInitial("1"));
    }

    @Test
    void toBoolean() {
        assertEquals(true, SimpleApis.toBoolean("true"));
        assertEquals(true, SimpleApis.toBoolean("1"));
        assertEquals(false, SimpleApis.toBoolean(null));
        assertEquals("", SimpleApis.toBoolean(""));
    }

    @Test
    void encodeUri() {
        assertEquals("rpc://playlist/import?text=%E6%99%B4%E5%A4%A9%20a", Support.encodeURI("rpc://playlist/import?text=晴天 a"));
    }
}
