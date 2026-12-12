/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.xpatches.extension.twitter.Utils;
import app.xpatches.extension.twitter.XLog;
import app.xpatches.extension.twitter.settings.Settings;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Connects {@link SavedPosts} to the app: where the posts of an account are saved, the
 * requests the responses belong to, and the media requests that saved files answer.
 */
@SuppressWarnings("unused")
public final class SavedPostsPatch {
    /**
     * The requests of an account are signed with a token that starts with the id of the account.
     */
    private static final Pattern ACCOUNT = Pattern.compile("oauth_token=\"(\\d+)-");

    /** The saved posts of the accounts, by the id of the account. */
    private static final Map<String, SavedPosts> ACCOUNTS = new HashMap<>();
    /** The account of the request that was handled last, null before the first one. */
    private static volatile String account;
    /** The request whose response the hooks are working on. */
    private static final ThreadLocal<Request> REQUEST = new ThreadLocal<>();
    /** If the response was replaced with a saved copy, so it must reach the app as a success. */
    private static final ThreadLocal<Boolean> REPLACED = new ThreadLocal<>();

    private SavedPostsPatch() {
    }

    /**
     * @return If this patch was included during patching. Modified during patching.
     */
    public static boolean isPatchIncluded() {
        return false;
    }

    /**
     * @return The saved posts of the account the request the hooks are working on is from.
     * Null while saving is off, and for a request that is not from an account.
     */
    public static SavedPosts posts() {
        if (!Settings.SAVE_POSTS.get()) return null;
        String id = account(REQUEST.get());
        return id == null ? null : storage(id);
    }

    /**
     * @return The saved posts of the account that is in use, whether saving is on or not,
     * to list and delete them. Null if there are none.
     */
    public static SavedPosts storage() {
        String id = account;
        if (id == null) {
            // No request was made yet: the account whose posts were saved last.
            File latest = null;
            for (File directory : directories()) {
                if (latest == null || directory.lastModified() > latest.lastModified()) latest = directory;
            }
            if (latest == null) return null;
            id = latest.getName();
        }
        return storage(id);
    }

    private static SavedPosts storage(String id) {
        synchronized (ACCOUNTS) {
            SavedPosts saved = ACCOUNTS.get(id);
            if (saved == null) {
                File root = root();
                if (root == null) return null;
                saved = new SavedPosts(new File(root, id), id, Settings.SAVE_POST_VIDEOS::get, XLog::i);
                ACCOUNTS.put(id, saved);
            }
            return saved;
        }
    }

    private static File root() {
        Context context = Utils.getContext();
        return context == null ? null : new File(new File(context.getFilesDir(), "xpatches"), "saved_posts");
    }

    /**
     * @return The directories of the accounts posts were saved for.
     */
    private static List<File> directories() {
        List<File> directories = new ArrayList<>();
        File root = root();
        File[] files = root == null ? null : root.listFiles();
        if (files == null) return directories;
        for (File file : files) {
            if (file.isDirectory() && file.getName().matches("\\d+")) directories.add(file);
        }
        return directories;
    }

    private static String account(Request request) {
        String authorization = request == null ? null : request.header("Authorization");
        if (authorization == null) return null;
        Matcher matcher = ACCOUNT.matcher(authorization);
        if (!matcher.find()) return null;
        String id = matcher.group(1);
        account = id;
        return id;
    }

    // region Requests

    public static void beginRequest(Request request) {
        REQUEST.set(request);
        REPLACED.remove();
    }

    public static void endRequest() {
        REQUEST.remove();
    }

    public static void replaced() {
        REPLACED.set(true);
    }

    /**
     * @return If the response was replaced with a saved copy since the request began.
     */
    public static boolean takeReplaced() {
        boolean replaced = Boolean.TRUE.equals(REPLACED.get());
        REPLACED.remove();
        return replaced;
    }

    /**
     * @return The variables of the request the hooks are working on, or null.
     */
    public static JSONObject variables() {
        Request request = REQUEST.get();
        if (request == null) return null;
        try {
            // Queries carry them in the address, the others in the body.
            String inUrl = request.url().queryParameter("variables");
            if (inUrl != null) return new JSONObject(inUrl);
            String body = read(request.body());
            if (body == null) return null;
            // They are sent as text that holds JSON, or as the JSON itself.
            Object variables = new JSONObject(body).opt("variables");
            if (variables instanceof String) return new JSONObject((String) variables);
            return variables instanceof JSONObject ? (JSONObject) variables : null;
        } catch (Throwable e) {
            XLog.w("Saved posts could not read the variables of " + request.url().encodedPath() + ": " + e);
            return null;
        }
    }

    /**
     * Reads a request body. A body can only write itself to a buffer, whose type is renamed
     * in the app and has no constructor left. An empty response body is read from a buffer of
     * its own, which is borrowed, and a buffer can be read as a channel, which is not renamed.
     */
    private static String read(RequestBody body) throws Exception {
        if (body == null) return null;
        Method writeTo = null;
        for (Method method : RequestBody.class.getMethods()) {
            if (method.getName().equals("writeTo") && method.getParameterCount() == 1) writeTo = method;
        }
        if (writeTo == null) return null;
        Class<?> sink = writeTo.getParameterTypes()[0];

        Object buffer = ResponseBody.class.getMethod("source").invoke(ResponseBody.create(new byte[0], null));
        if (!sink.isInstance(buffer) || !(buffer instanceof ReadableByteChannel)) buffer = allocateBuffer(sink);
        if (buffer == null) return null;

        writeTo.invoke(body, buffer);
        ReadableByteChannel channel = (ReadableByteChannel) buffer;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        ByteBuffer chunk = ByteBuffer.allocate(8192);
        while (channel.read(chunk) > 0) {
            bytes.write(chunk.array(), 0, chunk.position());
            chunk.clear();
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * @return A buffer made without its constructor: the class a sink hands out as its own
     * buffer, which starts out empty with every field unset. Null if there is no such class.
     */
    private static Object allocateBuffer(Class<?> sink) throws Exception {
        for (Method method : sink.getMethods()) {
            Class<?> type = method.getReturnType();
            if (method.getParameterCount() != 0 || type.isInterface() || !sink.isAssignableFrom(type)
                    || !ReadableByteChannel.class.isAssignableFrom(type)) {
                continue;
            }
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field instance = unsafe.getDeclaredField("theUnsafe");
            instance.setAccessible(true);
            return unsafe.getMethod("allocateInstance", Class.class).invoke(instance.get(null), type);
        }
        return null;
    }

    /**
     * Called with a response of the post view that is not JSON, which the hooks never see.
     *
     * @return The saved copy to answer with instead, or null.
     */
    public static byte[] conversationFallback(String operation) {
        try {
            if (!SavedPosts.CONVERSATION.equals(operation)) return null;
            SavedPosts saved = posts();
            if (saved == null) return null;
            String response = saved.onUnreadableConversation(variables());
            return response == null ? null : response.getBytes(StandardCharsets.UTF_8);
        } catch (Throwable e) {
            XLog.e("Saved posts failed on an unreadable response", e);
            return null;
        }
    }

    // endregion

    // region Media

    /**
     * Answers a media request the servers of X refuse with the saved file.
     *
     * @return The response to give the app.
     */
    public static Response serveMedia(Request request, Response response) {
        try {
            int code = response.code();
            if (code != 403 && code != 404 && code != 410) return response;
            String host = request.url().host();
            if (!host.endsWith("twimg.com")) return response;
            if (!Settings.SAVE_POSTS.get()) return response;
            // The request does not say which account it is for.
            File file = null;
            for (File directory : directories()) {
                SavedPosts saved = storage(directory.getName());
                file = saved == null ? null : saved.mediaFile(request.url().toString());
                if (file != null) break;
            }
            if (file == null) return response;

            long length = file.length();
            long start = 0;
            long end = length - 1;
            // Players ask for a part of a video when they seek.
            String range = request.header("Range");
            boolean partial = false;
            if (range != null && range.startsWith("bytes=")) {
                String[] bounds = range.substring(6).split("-", -1);
                try {
                    if (!bounds[0].isEmpty()) {
                        start = Long.parseLong(bounds[0]);
                        if (bounds.length > 1 && !bounds[1].isEmpty()) end = Math.min(end, Long.parseLong(bounds[1]));
                        partial = true;
                    }
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = length - 1;
                }
            }
            if (start < 0 || start > end) return response;

            byte[] bytes = new byte[(int) (end - start + 1)];
            try (InputStream input = new FileInputStream(file)) {
                long skipped = 0;
                while (skipped < start) {
                    long step = input.skip(start - skipped);
                    if (step <= 0) return response;
                    skipped += step;
                }
                int read = 0;
                while (read < bytes.length) {
                    int count = input.read(bytes, read, bytes.length - read);
                    if (count < 0) return response;
                    read += count;
                }
            }

            String type = SavedMedia.contentType(file);
            Response.Builder builder = response.newBuilder()
                    .code(partial ? 206 : 200)
                    .message(partial ? "Partial Content" : "OK")
                    .removeHeader("Content-Encoding")
                    .header("Content-Type", type)
                    .header("Content-Length", String.valueOf(bytes.length))
                    .header("Accept-Ranges", "bytes")
                    .body(ResponseBody.create(bytes, MediaType.parse(type)));
            if (partial) builder.header("Content-Range", "bytes " + start + "-" + end + "/" + length);
            ResponseBody refused = response.body();
            if (refused != null) refused.close();
            XLog.i("Saved posts answered " + request.url().encodedPath() + " with the saved file");
            return builder.build();
        } catch (Throwable e) {
            XLog.w("Saved posts could not answer " + request.url().encodedPath() + ": " + e);
            return response;
        }
    }

    // endregion
}
