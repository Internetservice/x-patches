/*
 * Ported from ReVanced Patches (GPLv3) - https://github.com/ReVanced/revanced-patches
 * Part of X Patches - https://github.com/Internetservice/x-patches
 */

package app.xpatches.extension.twitter.patches.hook.okhttp;

import android.util.Log;

import org.brotli.dec.BrotliInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.zip.GZIPInputStream;

import app.xpatches.extension.twitter.Utils;
import app.xpatches.extension.twitter.patches.hook.json.JsonHookPatch;
import app.xpatches.extension.twitter.patches.savedposts.SavedPostsPatch;
import app.xpatches.extension.twitter.settings.Settings;
import app.xpatches.extension.twitter.utils.stream.StreamUtils;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OkHttp network interceptor that runs the GraphQL responses through the JSON hooks
 * and optionally drops the analytics uploads.
 * Instantiated from the hooked OkHttpClient.Builder.build() method.
 */
@SuppressWarnings("unused")
public final class CustomNetworkInterceptorPatch implements Interceptor {
    /**
     * X routes its API through GraphQL.
     */
    private static final List<String> URL_FILTER_KEYWORD_LIST = List.of("/graphql/");

    private static final String ANALYTICS_PATH_KEYWORD = "/jot/";

    /**
     * If an interceptor further out is already handling the call. Every client that is built
     * from another gets the interceptor again, so a call passes through several of them.
     */
    private static final ThreadLocal<Boolean> HANDLING = new ThreadLocal<>();

    @Override
    public Response intercept(Chain chain) throws IOException {
        if (Boolean.TRUE.equals(HANDLING.get())) return chain.proceed(chain.request());
        HANDLING.set(true);
        try {
            return handle(chain);
        } finally {
            HANDLING.remove();
        }
    }

    private Response handle(Chain chain) throws IOException {
        Request request = chain.request();
        String path = request.url().encodedPath();

        if (path.contains(ANALYTICS_PATH_KEYWORD) && Settings.DISABLE_ANALYTICS.get()) {
            // Pretend the upload succeeded so the app discards the queued events.
            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(new byte[0], MediaType.parse("application/json")))
                    .build();
        }

        if (path.contains("badge_count") && Settings.HIDE_NAV_BADGES.get()) {
            // The unread counts of the navigation bar: every count becomes zero.
            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create("{}".getBytes(), MediaType.parse("application/json")))
                    .build();
        }

        boolean isTargetUrl = false;
        for (String keyword : URL_FILTER_KEYWORD_LIST) {
            if (path.contains(keyword)) {
                isTargetUrl = true;
                break;
            }
        }

        if (!isTargetUrl) {
            Response response = chain.proceed(request);
            // Media of a saved post that the servers no longer have.
            return SavedPostsPatch.isPatchIncluded() ? SavedPostsPatch.serveMedia(request, response) : response;
        }

        Response response;
        try {
            response = chain.proceed(request);
        } catch (Exception e) {
            Log.e(Utils.LOG_TAG, "<-- [FAILED] " + path + " : " + e.getMessage());
            throw e;
        }

        String operation = path.substring(path.lastIndexOf('/') + 1);
        boolean savedPosts = SavedPostsPatch.isPatchIncluded();
        if (savedPosts) SavedPostsPatch.onCall(chain, operation);
        SavedPostsPatch.beginRequest(request);
        try {
            Response hooked = hook(response, operation);
            // The replies of a saved post, loaded while the app is in use anyway.
            if (savedPosts) SavedPostsPatch.loadReplies();
            return hooked;
        } finally {
            SavedPostsPatch.endRequest();
        }
    }

    private Response hook(Response response, String operation) {
        ResponseBody body = response.body();
        MediaType contentType = body == null ? null : body.contentType();
        if (body == null || contentType != null && !"json".equalsIgnoreCase(contentType.subtype())) {
            // An answer without JSON, such as an error page, may be about a saved post.
            byte[] saved = SavedPostsPatch.isPatchIncluded() ? SavedPostsPatch.conversationFallback(operation) : null;
            if (saved == null) return response;
            if (body != null) body.close();
            return success(response, saved, false);
        }

        try {
            String encoding = response.header("Content-Encoding");
            InputStream responseStream = body.byteStream();
            boolean decoded = false;
            if ("gzip".equalsIgnoreCase(encoding)) {
                responseStream = new GZIPInputStream(responseStream);
                decoded = true;
            } else if ("br".equalsIgnoreCase(encoding)) {
                responseStream = new BrotliInputStream(responseStream);
                decoded = true;
            }
            byte[] rawBytes = StreamUtils.readAllBytes(responseStream);

            JsonHookPatch.setCurrentOperation(operation);
            InputStream modifiedStream;
            try {
                modifiedStream = JsonHookPatch.parseJsonHook(new ByteArrayInputStream(rawBytes));
            } finally {
                JsonHookPatch.setCurrentOperation(null);
            }
            byte[] modifiedData = StreamUtils.readAllBytes(modifiedStream);

            if (modifiedData.length == 0) {
                // Not JSON after all, which the hooks never see.
                byte[] saved = SavedPostsPatch.isPatchIncluded() ? SavedPostsPatch.conversationFallback(operation) : null;
                if (saved != null) return success(response, saved, decoded);
                Log.w(Utils.LOG_TAG, "JsonHookPatch returned empty stream, falling back to raw data.");
                modifiedData = rawBytes;
            }

            // A saved copy took the place of an answer that may have been an error.
            if (SavedPostsPatch.takeReplaced()) return success(response, modifiedData, decoded);

            Response.Builder responseBuilder = response.newBuilder();

            if (decoded) {
                responseBuilder.removeHeader("Content-Encoding");
                responseBuilder.removeHeader("Content-Length");
            }

            return responseBuilder
                    .body(ResponseBody.create(modifiedData, contentType))
                    .build();

        } catch (Exception e) {
            Log.e(Utils.LOG_TAG, "Failed to intercept response of " + operation, e);
            return response;
        }
    }

    /**
     * @return The response as a successful JSON answer with the given body.
     */
    private static Response success(Response response, byte[] json, boolean decoded) {
        Response.Builder builder = response.newBuilder()
                .code(200)
                .message("OK")
                .removeHeader("Content-Length");
        if (decoded || response.header("Content-Encoding") != null) builder.removeHeader("Content-Encoding");
        return builder
                .header("Content-Type", "application/json; charset=utf-8")
                .body(ResponseBody.create(json, MediaType.parse("application/json; charset=utf-8")))
                .build();
    }
}
