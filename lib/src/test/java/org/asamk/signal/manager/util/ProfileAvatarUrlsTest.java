package org.asamk.signal.manager.util;

import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.config.ServiceConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProfileAvatarUrlsTest {

    private static final String PATH = "profiles/abc";
    private static final String URL = "https://cdn.signal.org/profiles/abc";
    private static final String OTHER_CDN_URL = "https://cdn3.signal.org/profiles/abc";

    private final ProfileAvatarUrls urls = new ProfileAvatarUrls("https://cdn.signal.org/");

    @Test
    void usesCdn0OfTheServiceEnvironment() {
        assertEquals("https://cdn.signal.org/", getBaseUrl(ServiceEnvironment.LIVE));
        assertEquals("https://cdn-staging.signal.org/", getBaseUrl(ServiceEnvironment.STAGING));
    }

    private static String getBaseUrl(ServiceEnvironment environment) {
        final var config = ServiceConfig.getServiceEnvironmentConfig(environment, "test");
        return ProfileAvatarUrls.from(config.signalServiceConfiguration()).cdn0BaseUrl();
    }

    @Test
    void toUrl() {
        assertEquals("", urls.toUrl(null));
        assertEquals("", urls.toUrl(""));
        assertEquals(URL, urls.toUrl(PATH));
        assertEquals(OTHER_CDN_URL, urls.toUrl(OTHER_CDN_URL));
    }

    @Test
    void toPath() {
        assertEquals(PATH, urls.toCdn0Path(URL));
        assertEquals(OTHER_CDN_URL, urls.toCdn0Path(OTHER_CDN_URL));
        assertEquals(PATH, urls.toLegacyPath(URL));
        assertEquals("", urls.toLegacyPath(OTHER_CDN_URL));
        assertEquals("", urls.toLegacyPath(""));
    }

    @Test
    void resolve() {
        assertEquals(URL, urls.resolve(URL, PATH));
        // Written by a client that doesn't know the URL field
        assertEquals(URL, urls.resolve("", PATH));
        assertEquals(URL, urls.resolve("https://cdn.signal.org/profiles/stale", PATH));
        assertEquals("", urls.resolve(URL, ""));
        // Not expressible as legacy path
        assertEquals(OTHER_CDN_URL, urls.resolve(OTHER_CDN_URL, ""));
        assertEquals("", urls.resolve("", ""));
    }
}
