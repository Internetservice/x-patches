/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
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
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Connects {@link SavedPosts} to the app: where the posts of an account are saved, the
 * requests the responses belong to, the media requests that saved files answer, and the
 * requests that load the replies of saved posts.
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
    /**
     * What it takes to load the replies of a post the way the app does when the post is opened.
     */
    private static final class Loader {
        /** The client of the app, whose interceptors sign a request for the account. */
        OkHttpClient client;
        /** The request for a post with its replies, as the app made it, before it was signed. */
        Request template;
        boolean templateRead;
    }

    /** The loaders of the accounts, by the id of the account. */
    private static final Map<String, Loader> LOADERS = new HashMap<>();
    private static final String TEMPLATE_FILE = "conversation_request.json";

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
                saved = new SavedPosts(new File(root, id), id, Settings.SAVE_POST_VIDEOS::get, Settings.SAVE_POST_REPLIES::get,
                        SavedPostsPatch::rule, SavedPostsPatch::keepUnmatched, XLog::i);
                ACCOUNTS.put(id, saved);
            }
            return saved;
        }
    }

    // region Which posts are saved

    /** The rules to choose from, in the order of the RULE constants of {@link SavedPosts}. */
    public static final String[] RULE_LABELS = {"Liked or bookmarked", "Liked", "Bookmarked", "Liked and bookmarked"};
    public static final String[] KEEP_LABELS = {"Delete the copy", "Keep the copy until I delete it"};

    /**
     * @return Which posts are saved, one of the RULE constants of {@link SavedPosts}.
     */
    public static int rule() {
        android.content.SharedPreferences preferences = Settings.preferences();
        int rule = preferences == null ? 0 : preferences.getInt(Settings.KEY_SAVE_POSTS_RULE, SavedPosts.RULE_EITHER);
        return rule < 0 || rule >= RULE_LABELS.length ? SavedPosts.RULE_EITHER : rule;
    }

    /**
     * @return If the copy of a post that is no longer one to save is kept instead of deleted.
     */
    public static boolean keepUnmatched() {
        android.content.SharedPreferences preferences = Settings.preferences();
        return preferences != null && preferences.getBoolean(Settings.KEY_SAVE_POSTS_KEEP, false);
    }

    /**
     * @return How many saved posts of all accounts the rule would not save, and how many of
     * those X no longer has.
     */
    public static int[] unmatched(int rule) {
        int[] counts = new int[2];
        for (File directory : directories()) {
            SavedPosts saved = storage(directory.getName());
            if (saved == null) continue;
            int[] of = saved.unmatched(rule);
            counts[0] += of[0];
            counts[1] += of[1];
        }
        return counts;
    }

    /**
     * Sets which posts are saved and what happens to the others, and deletes the copies of
     * the others in all accounts unless they are kept.
     */
    public static void setRule(int rule, boolean keepUnmatched) {
        android.content.SharedPreferences preferences = Settings.preferences();
        if (preferences == null) return;
        // The saved posts ask for the settings while they delete, so these are written first.
        preferences.edit().putInt(Settings.KEY_SAVE_POSTS_RULE, rule).putBoolean(Settings.KEY_SAVE_POSTS_KEEP, keepUnmatched).commit();
        if (keepUnmatched) return;
        for (File directory : directories()) {
            SavedPosts saved = storage(directory.getName());
            if (saved != null) saved.deleteUnmatched();
        }
    }

    // endregion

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

    // region Replies

    /**
     * Called with every call to the API. Remembers the client, and the request for a post
     * with its replies, for {@link #loadReplies()} to make such a request itself.
     */
    public static void onCall(Interceptor.Chain chain, String operation) {
        try {
            String id = account(chain.request());
            if (id == null) return;
            Loader loader = loader(id);
            Call call = chain.call();
            boolean conversation = SavedPosts.CONVERSATION.equals(operation);
            // The client that asks for posts is the one to ask with, any other one of the API until it is known.
            if (loader.client == null || conversation) {
                OkHttpClient client = clientOf(call);
                if (client != null) loader.client = client;
            }
            if (!conversation) return;

            // The request before the app added what is only good for this one request.
            Request original = call.request();
            String variables = original.url().queryParameter("variables");
            if (!"GET".equals(original.method()) || variables == null || !new JSONObject(variables).isNull("cursor")) return;
            boolean first = loader.template == null;
            boolean changed = first || !original.url().encodedPath().equals(loader.template.url().encodedPath());
            loader.template = original;
            loader.templateRead = true;
            if (changed) writeTemplate(id, original);
        } catch (Throwable e) {
            XLog.w("Saved posts could not look at the request of " + operation + ": " + e);
        }
    }

    /**
     * Called after a response of the API was handled. Loads the replies of the next saved post
     * that has none, if it is time for it: the app itself makes the request, signs it, and
     * the response is handled like the one of a post that was opened.
     */
    public static void loadReplies() {
        String account = null;
        SavedPosts posts = null;
        String post = null;
        try {
            if (!Settings.SAVE_POSTS.get() || !Settings.SAVE_POST_REPLIES.get()) return;
            account = account(REQUEST.get());
            if (account == null) return;
            Loader loader = loader(account);
            if (loader.client == null) return;
            if (loader.template == null && !loader.templateRead) {
                loader.templateRead = true;
                loader.template = readTemplate(account);
            }
            if (loader.template == null) return;
            posts = storage(account);
            post = posts == null ? null : posts.nextReplies(System.currentTimeMillis());
            if (post == null) return;

            HttpUrl url = loader.template.url();
            JSONObject variables = new JSONObject(url.queryParameter("variables"));
            variables.put("postId", post);
            variables.put("cursor", JSONObject.NULL);
            Request request = loader.template.newBuilder()
                    .url(url.newBuilder().setQueryParameter("variables", variables.toString()).build())
                    // The app marks the requests nobody waits for this way.
                    .header("X-Polling-Request", "true")
                    .build();

            SavedPosts saved = posts;
            String id = post;
            String owner = account;
            loader.client.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    saved.repliesFailed(id, String.valueOf(e), System.currentTimeMillis());
                }

                @Override
                public void onResponse(Call call, Response response) {
                    int code = response.code();
                    response.close();
                    if (code == 200) return;
                    saved.repliesFailed(id, "X answered " + code, System.currentTimeMillis());
                    // The app was updated since the request was noted: it asks differently now.
                    if (code == 400 || code == 404) forgetTemplate(owner);
                }
            });
        } catch (Throwable e) {
            if (posts != null && post != null) posts.repliesFailed(post, String.valueOf(e), System.currentTimeMillis());
            else XLog.w("Saved posts could not load replies: " + e);
        }
    }

    private static Loader loader(String account) {
        synchronized (LOADERS) {
            Loader loader = LOADERS.get(account);
            if (loader == null) {
                loader = new Loader();
                LOADERS.put(account, loader);
            }
            return loader;
        }
    }

    private static OkHttpClient clientOf(Call call) throws IllegalAccessException {
        for (Class<?> type = call.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != OkHttpClient.class) continue;
                field.setAccessible(true);
                return (OkHttpClient) field.get(call);
            }
        }
        return null;
    }

    private static File templateFile(String account) {
        File root = root();
        return root == null ? null : new File(new File(root, account), TEMPLATE_FILE);
    }

    /**
     * Keeps the request for the next start of the app, when no post may be opened before
     * one is liked. It has nothing of the account in it but the post that was opened.
     */
    private static void writeTemplate(String account, Request request) {
        File file = templateFile(account);
        if (file == null) return;
        try {
            JSONObject json = new JSONObject();
            json.put("url", request.url().toString());
            JSONObject headers = new JSONObject();
            for (String name : request.headers().names()) headers.put(name, request.header(name));
            json.put("headers", headers);
            file.getParentFile().mkdirs();
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            XLog.w("Saved posts could not keep the request for replies: " + e);
        }
    }

    private static Request readTemplate(String account) {
        File file = templateFile(account);
        if (file == null || !file.isFile()) return null;
        try (InputStream input = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) bytes.write(buffer, 0, read);
            JSONObject json = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            Request.Builder builder = new Request.Builder().url(json.getString("url"));
            JSONObject headers = json.optJSONObject("headers");
            for (java.util.Iterator<String> names = headers == null ? null : headers.keys(); names != null && names.hasNext(); ) {
                String name = names.next();
                builder.header(name, headers.getString(name));
            }
            return builder.build();
        } catch (Exception e) {
            return null;
        }
    }

    private static void forgetTemplate(String account) {
        loader(account).template = null;
        File file = templateFile(account);
        if (file != null) file.delete();
    }

    // endregion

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
