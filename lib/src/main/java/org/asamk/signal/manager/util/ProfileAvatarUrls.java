package org.asamk.signal.manager.util;

import org.signal.network.config.SignalServiceConfiguration;

/**
 * The storage service contains full URLs for profile avatars, while the server and older clients only know paths relative to CDN0.
 * This converts between the two.
 * <p>
 * Locally, avatars on CDN0 are stored as relative paths, just like the server returns them, all others as full URLs.
 *
 * @param cdn0BaseUrl base URL of CDN0, including the trailing slash
 */
public record ProfileAvatarUrls(String cdn0BaseUrl) {

    public static ProfileAvatarUrls from(SignalServiceConfiguration configuration) {
        return new ProfileAvatarUrls(configuration.getSignalCdnUrlMap().get(0)[0].getUrl() + "/");
    }

    /**
     * Converts a CDN0-relative path to a full URL. Values that are already URLs are returned unchanged.
     *
     * @return the full URL or an empty string if there is no avatar
     */
    public String toUrl(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        return path.contains("://") ? path : cdn0BaseUrl + path;
    }

    /**
     * @return the CDN0-relative path for the URL, or the unchanged URL if it's not on CDN0
     */
    public String toCdn0Path(String url) {
        return url.startsWith(cdn0BaseUrl) ? url.substring(cdn0BaseUrl.length()) : url;
    }

    /**
     * @return the value for the legacy avatarUrlPath field, empty if the URL can't be expressed as a CDN0 path
     */
    public String toLegacyPath(String url) {
        return url.startsWith(cdn0BaseUrl) ? toCdn0Path(url) : "";
    }

    /**
     * Determines the avatar URL from a record containing both the full URL and the legacy path.
     * <p>
     * Clients that don't know about the URL field only update the path and keep the stale URL as an unknown field.
     * So if the two disagree, the path is assumed to be the more recent one.
     *
     * @return the full URL or an empty string if there is no avatar
     */
    public String resolve(String url, String path) {
        return toLegacyPath(url).equals(path) ? url : toUrl(path);
    }
}
