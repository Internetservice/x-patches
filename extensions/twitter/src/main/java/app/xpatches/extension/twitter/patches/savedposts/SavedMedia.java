/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * The photos, videos and avatars of the saved posts. A file is named after the address X
 * serves it from, without the size, so any size the app asks for finds the saved file.
 */
final class SavedMedia {
    /**
     * A file to download for a post.
     */
    static final class Download {
        final String name;
        final String url;
        /** The address to fall back to, the one X sent, or null. */
        final String fallbackUrl;

        Download(String name, String url, String fallbackUrl) {
            this.name = name;
            this.url = url;
            this.fallbackUrl = fallbackUrl;
        }
    }

    /**
     * Bigger videos are not saved. A saved video is handed to the player from memory.
     */
    static final long MAX_VIDEO_BYTES = 80L * 1024 * 1024;

    private static final String[] EXTENSIONS = {"jpg", "png", "webp", "gif", "jpeg", "mp4"};
    private static final Pattern AVATAR_SIZE = Pattern.compile("_(normal|bigger|mini|reasonably_small|x\\d+|\\d+x\\d+)$");

    private final File directory;
    private final BooleanSupplier saveVideos;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "xpatches-saved-media");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final Set<String> downloading = Collections.synchronizedSet(new HashSet<>());

    SavedMedia(File directory, BooleanSupplier saveVideos) {
        this.directory = directory;
        this.saveVideos = saveVideos;
        directory.mkdirs();
    }

    File directory() {
        return directory;
    }

    /**
     * @return What identifies the media at the address whatever its size is, or null if the
     * address is not one of the media servers of X.
     */
    static String key(String url) {
        if (url == null) return null;
        int scheme = url.indexOf("://");
        if (scheme < 0) return null;
        int pathStart = url.indexOf('/', scheme + 3);
        if (pathStart < 0) return null;
        String host = url.substring(scheme + 3, pathStart);
        if (!host.endsWith("twimg.com")) return null;

        int end = url.length();
        int query = url.indexOf('?', pathStart);
        if (query >= 0) end = query;
        int fragment = url.indexOf('#', pathStart);
        if (fragment >= 0 && fragment < end) end = fragment;
        String path = url.substring(pathStart, end);

        // A video is one file per quality.
        if (host.startsWith("video.")) return host + path;

        int slash = path.lastIndexOf('/');
        // Sizes are asked for as "name.jpg:large", "name?format=jpg&name=large" or "name_normal.jpg".
        int colon = path.lastIndexOf(':');
        if (colon > slash) path = path.substring(0, colon);
        int dot = path.lastIndexOf('.');
        if (dot > slash) path = path.substring(0, dot);
        if (path.startsWith("/profile_images/")) path = AVATAR_SIZE.matcher(path).replaceFirst("");
        return host + path;
    }

    private static String extension(String url, String fallback) {
        int end = url.length();
        int query = url.indexOf('?');
        if (query >= 0) end = query;
        String path = url.substring(0, end);
        int slash = path.lastIndexOf('/');
        int colon = path.lastIndexOf(':');
        if (colon > slash) path = path.substring(0, colon);
        int dot = path.lastIndexOf('.');
        if (dot <= slash) return fallback;
        String extension = path.substring(dot + 1).toLowerCase(java.util.Locale.US);
        for (String known : EXTENSIONS) {
            if (known.equals(extension)) return extension;
        }
        return fallback;
    }

    static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    /**
     * @return The saved file of the media at the address, or null if it is not saved.
     */
    File find(String url) {
        String key = key(url);
        if (key == null) return null;
        String hash = hash(key);
        for (String extension : EXTENSIONS) {
            File file = new File(directory, hash + "." + extension);
            if (file.isFile()) return file;
        }
        return null;
    }

    static String contentType(File file) {
        String name = file.getName();
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    /**
     * @return The files the post needs: its photos, the previews and one quality of its videos,
     * and the avatars of the authors in it.
     */
    List<Download> downloads(JSONObject post) {
        Map<String, Download> downloads = new LinkedHashMap<>();
        collect(post, downloads);
        return new ArrayList<>(downloads.values());
    }

    private void collect(Object node, Map<String, Download> downloads) {
        if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) collect(array.opt(i), downloads);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject object = (JSONObject) node;

        String image = object.isNull("original_img_url") ? null : object.optString("original_img_url", null);
        if (image != null) addImage(image, downloads);

        String avatar = object.isNull("image_url") ? null : object.optString("image_url", null);
        if (avatar != null && avatar.contains("/profile_images/")) addAvatar(avatar, downloads);

        JSONArray variants = object.optJSONArray("variants");
        if (variants != null) {
            // The quality that is saved stays the one of the video, whatever is the best one now.
            JSONObject variant = savedVariant(variants);
            if (variant == null && saveVideos.getAsBoolean()) variant = bestVariant(variants, object.optLong("duration_millis", 0));
            String url = variant == null ? null : variant.optString("url", null);
            String key = key(url);
            if (key != null) downloads.put(key, new Download(hash(key) + ".mp4", url, null));
        }

        Iterator<String> keys = object.keys();
        while (keys.hasNext()) collect(object.opt(keys.next()), downloads);
    }

    private void addImage(String url, Map<String, Download> downloads) {
        String key = key(url);
        if (key == null || downloads.containsKey(key)) return;
        String extension = extension(url, "jpg");
        // Photos are asked for in their original size, previews of videos have one size.
        String original = key.contains("/media/") ? "https://" + key + "?format=" + extension + "&name=orig" : url;
        downloads.put(key, new Download(hash(key) + "." + extension, original, original.equals(url) ? null : url));
    }

    private void addAvatar(String url, Map<String, Download> downloads) {
        String key = key(url);
        if (key == null || downloads.containsKey(key)) return;
        String extension = extension(url, "jpg");
        downloads.put(key, new Download(hash(key) + "." + extension, "https://" + key + "_400x400." + extension, url));
    }

    /**
     * @return The quality of the video that is saved, or null if none is.
     */
    JSONObject savedVariant(JSONArray variants) {
        for (int i = 0; i < variants.length(); i++) {
            JSONObject variant = variants.optJSONObject(i);
            if (variant != null && find(variant.isNull("url") ? null : variant.optString("url", null)) != null) return variant;
        }
        return null;
    }

    /**
     * @return The MP4 with the highest bit rate that stays below {@link #MAX_VIDEO_BYTES},
     * or the smallest one if all are bigger. Null if the video is only offered as a stream.
     */
    static JSONObject bestVariant(JSONArray variants, long durationMillis) {
        JSONObject best = null;
        long bestRate = -1;
        JSONObject smallest = null;
        long smallestRate = Long.MAX_VALUE;
        for (int i = 0; i < variants.length(); i++) {
            JSONObject variant = variants.optJSONObject(i);
            if (variant == null) continue;
            String url = variant.optString("url", "");
            String type = variant.optString("content_type", "");
            if (!type.contains("mp4") && !url.contains(".mp4")) continue;
            long rate = variant.isNull("bit_rate") ? 0 : variant.optLong("bit_rate", 0);
            if (rate < smallestRate) {
                smallestRate = rate;
                smallest = variant;
            }
            long bytes = rate / 8 * (durationMillis / 1000);
            if (bytes <= MAX_VIDEO_BYTES && rate > bestRate) {
                bestRate = rate;
                best = variant;
            }
        }
        return best != null ? best : smallest;
    }

    /**
     * Downloads the files that are not saved yet in the background.
     *
     * @param onDone Called when every file of the list was tried, with whether all are saved.
     */
    void download(List<Download> downloads, java.util.function.Consumer<Boolean> onDone) {
        List<Download> missing = new ArrayList<>();
        for (Download download : downloads) {
            if (!new File(directory, download.name).isFile()) missing.add(download);
        }
        if (missing.isEmpty()) {
            onDone.accept(true);
            return;
        }
        executor.execute(() -> {
            boolean complete = true;
            for (Download download : missing) {
                File file = new File(directory, download.name);
                if (file.isFile() || !downloading.add(download.name)) continue;
                try {
                    if (!fetch(download.url, file) && (download.fallbackUrl == null || !fetch(download.fallbackUrl, file))) {
                        complete = false;
                    }
                } finally {
                    downloading.remove(download.name);
                }
            }
            onDone.accept(complete);
        });
    }

    private boolean fetch(String address, File file) {
        File temporary = new File(directory, file.getName() + ".tmp");
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(true);
            if (connection.getResponseCode() != 200) return false;
            long length = connection.getContentLengthLong();
            if (file.getName().endsWith(".mp4") && length > MAX_VIDEO_BYTES) return false;

            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[65536];
                long total = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    total += read;
                    if (total > MAX_VIDEO_BYTES) return false;
                }
                if (length > 0 && total != length) return false;
            }
            return temporary.renameTo(file);
        } catch (Exception e) {
            return false;
        } finally {
            temporary.delete();
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * Leaves the saved quality as the only one a video of the post offers, so the player asks
     * for the file that is saved. Videos that are not saved are left alone.
     */
    void keepSavedVariants(Object node) {
        if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) keepSavedVariants(array.opt(i));
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject object = (JSONObject) node;

        JSONArray variants = object.optJSONArray("variants");
        JSONObject variant = variants == null ? null : savedVariant(variants);
        if (variant != null) {
            JSONArray saved = new JSONArray();
            saved.put(variant);
            try {
                object.put("variants", saved);
            } catch (Exception ignored) {
            }
        }

        Iterator<String> keys = object.keys();
        while (keys.hasNext()) keepSavedVariants(object.opt(keys.next()));
    }

    void delete(List<String> names) {
        for (String name : names) new File(directory, name).delete();
    }

    long size() {
        return SavedPostStore.size(directory);
    }
}
