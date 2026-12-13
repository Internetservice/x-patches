/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The saved posts on disk: an index of what is saved, the post of each entry as X sent it,
 * the replies that were loaded for it, and the media files.
 * <p>
 * Not thread safe, {@link SavedPosts} serializes the access.
 */
final class SavedPostStore {
    /**
     * What is known about a saved post without reading its file.
     */
    static final class Entry {
        final String id;
        String name = "";
        String screenName = "";
        String text = "";
        /** When the post was written, saved, and last written to disk, in milliseconds. */
        long createdAt;
        long savedAt;
        long refreshedAt;
        boolean liked;
        boolean bookmarked;
        /** If the user saved the post with the save button, whatever else it is. */
        boolean manual;
        /** When X said the post is gone, 0 while it is not known to be. */
        long deletedAt;
        /** What X said about the post when it was gone, such as that the author deleted it. */
        String reason;
        /** Since when the Likes and the Bookmarks of X leave the post out, 0 while they list it. */
        long likeMissing;
        long bookmarkMissing;
        /** When X last sent the post although a list left it out, 0 if it never did. */
        long aliveAt;
        /**
         * How much of the post the copy has: {@link SavedPosts#FULL}, {@link SavedPosts#QUOTED}
         * or {@link SavedPosts#NESTED}.
         */
        int form;
        /** How many photos and videos the copy has of the post, and of the post it quotes. */
        int mediaItems;
        int quoteMediaItems;
        /** If the copy has the post this one quotes. */
        boolean quote;
        /** What X no longer has of the post and the copy does: {@link SavedPosts#MEDIA}, {@link SavedPosts#QUOTE}. */
        int lost;
        /** If the replies of the post are saved. */
        boolean conversation;
        /** When the replies of the post were last asked for without the post being opened, 0 if never. */
        long repliesTriedAt;
        /** If every media file of the post is downloaded. */
        boolean mediaComplete;
        /** The names of the media files of the post. */
        final List<String> media = new ArrayList<>();

        Entry(String id) {
            this.id = id;
        }

        /**
         * @return If a list leaves the post out, and X did not send the post since.
         */
        boolean missing() {
            return likeMissing > aliveAt || bookmarkMissing > aliveAt;
        }

        /**
         * @return If X is taken to no longer have the post: it said so, or left it out of a list.
         */
        boolean unavailable() {
            return deletedAt != 0 || missing();
        }

        JSONObject toJson() throws org.json.JSONException {
            JSONObject json = new JSONObject();
            json.put("id", id);
            json.put("name", name);
            json.put("screen_name", screenName);
            json.put("text", text);
            json.put("created_at", createdAt);
            json.put("saved_at", savedAt);
            json.put("refreshed_at", refreshedAt);
            json.put("liked", liked);
            json.put("bookmarked", bookmarked);
            json.put("manual", manual);
            json.put("deleted_at", deletedAt);
            if (reason != null) json.put("reason", reason);
            json.put("like_missing", likeMissing);
            json.put("bookmark_missing", bookmarkMissing);
            json.put("alive_at", aliveAt);
            json.put("form", form);
            json.put("media_items", mediaItems);
            json.put("quote_media_items", quoteMediaItems);
            json.put("quote", quote);
            json.put("lost", lost);
            json.put("conversation", conversation);
            json.put("replies_tried_at", repliesTriedAt);
            json.put("media_complete", mediaComplete);
            json.put("media", new JSONArray(media));
            return json;
        }

        static Entry fromJson(JSONObject json) {
            Entry entry = new Entry(json.optString("id"));
            entry.name = json.optString("name");
            entry.screenName = json.optString("screen_name");
            entry.text = json.optString("text");
            entry.createdAt = json.optLong("created_at");
            entry.savedAt = json.optLong("saved_at");
            entry.refreshedAt = json.optLong("refreshed_at");
            entry.liked = json.optBoolean("liked");
            entry.bookmarked = json.optBoolean("bookmarked");
            entry.manual = json.optBoolean("manual");
            entry.deletedAt = json.optLong("deleted_at");
            entry.reason = json.isNull("reason") ? null : json.optString("reason", null);
            entry.likeMissing = json.optLong("like_missing");
            entry.bookmarkMissing = json.optLong("bookmark_missing");
            entry.aliveAt = json.optLong("alive_at");
            entry.form = json.optInt("form");
            entry.mediaItems = json.optInt("media_items");
            entry.quoteMediaItems = json.optInt("quote_media_items");
            entry.quote = json.optBoolean("quote");
            entry.lost = json.optInt("lost");
            entry.conversation = json.optBoolean("conversation");
            entry.repliesTriedAt = json.optLong("replies_tried_at");
            entry.mediaComplete = json.optBoolean("media_complete");
            JSONArray media = json.optJSONArray("media");
            if (media != null) {
                for (int i = 0; i < media.length(); i++) entry.media.add(media.optString(i));
            }
            return entry;
        }
    }

    private final File index;
    private final File posts;
    private final File conversations;
    private final File templates;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /**
     * The posts of the Likes and of the Bookmarks in the order of the list, from the top, with
     * the ones X no longer lists where they were.
     */
    private final List<String> likesOrder = new ArrayList<>();
    private final List<String> bookmarksOrder = new ArrayList<>();
    private boolean dirty;

    SavedPostStore(File directory) {
        index = new File(directory, "index.json");
        posts = new File(directory, "posts");
        conversations = new File(directory, "conversations");
        templates = new File(directory, "templates");
        posts.mkdirs();
        conversations.mkdirs();
        templates.mkdirs();
        load();
    }

    private void load() {
        JSONObject json = readJson(index);
        if (json == null) return;
        read(json.optJSONArray("likes_order"), likesOrder);
        read(json.optJSONArray("bookmarks_order"), bookmarksOrder);
        JSONArray saved = json.optJSONArray("posts");
        if (saved == null) return;
        for (int i = 0; i < saved.length(); i++) {
            JSONObject post = saved.optJSONObject(i);
            if (post == null || post.optString("id").isEmpty()) continue;
            Entry entry = Entry.fromJson(post);
            entries.put(entry.id, entry);
        }
    }

    private static void read(JSONArray ids, List<String> order) {
        for (int i = 0; ids != null && i < ids.length(); i++) order.add(ids.optString(i));
    }

    Entry get(String id) {
        return entries.get(id);
    }

    /**
     * @return The order of the Likes or of the Bookmarks. {@link #changed()} after changing it.
     */
    List<String> order(boolean likes) {
        return likes ? likesOrder : bookmarksOrder;
    }

    Collection<Entry> all() {
        return entries.values();
    }

    /**
     * @return The entry of the post, created if the post was not saved yet.
     */
    Entry getOrCreate(String id, long now) {
        Entry entry = entries.get(id);
        if (entry == null) {
            entry = new Entry(id);
            entry.savedAt = now;
            entries.put(id, entry);
            dirty = true;
        }
        return entry;
    }

    void changed() {
        dirty = true;
    }

    /**
     * Forgets the post and deletes its files, except the media, which the caller owns.
     */
    void remove(String id) {
        if (entries.remove(id) == null) return;
        postFile(id).delete();
        conversationFile(id).delete();
        dirty = true;
    }

    /**
     * Writes the index if anything changed since it was last written.
     */
    void flush() {
        if (!dirty) return;
        try {
            JSONObject json = new JSONObject();
            json.put("version", 1);
            JSONArray saved = new JSONArray();
            for (Entry entry : entries.values()) saved.put(entry.toJson());
            json.put("posts", saved);
            json.put("likes_order", new JSONArray(likesOrder));
            json.put("bookmarks_order", new JSONArray(bookmarksOrder));
            write(index, json.toString());
            dirty = false;
        } catch (Exception e) {
            // Kept in memory, the next change writes it again.
        }
    }

    private File postFile(String id) {
        return new File(posts, id + ".json");
    }

    private File conversationFile(String id) {
        return new File(conversations, id + ".json");
    }

    void writePost(String id, String json) throws IOException {
        write(postFile(id), json);
    }

    /**
     * @return The post as X sent it, the object holding its id and result, or null.
     */
    JSONObject readPost(String id) {
        return readJson(postFile(id));
    }

    void writeConversation(String id, String json) throws IOException {
        write(conversationFile(id), json);
    }

    /**
     * @return The data of the response that listed the post with its replies, or null.
     */
    JSONObject readConversation(String id) {
        return readJson(conversationFile(id));
    }

    void writeTemplate(String name, String json) throws IOException {
        write(new File(templates, name + ".json"), json);
    }

    JSONObject readTemplate(String name) {
        return readJson(new File(templates, name + ".json"));
    }

    /**
     * @return How long ago the template was written in milliseconds, or -1 if there is none.
     */
    long templateAge(String name, long now) {
        File file = new File(templates, name + ".json");
        return file.isFile() ? now - file.lastModified() : -1;
    }

    /**
     * @return The bytes the posts and replies take on disk, without the media.
     */
    long size() {
        return size(posts) + size(conversations);
    }

    static long size(File directory) {
        long total = 0;
        File[] files = directory.listFiles();
        if (files == null) return 0;
        for (File file : files) total += file.length();
        return total;
    }

    private static JSONObject readJson(File file) {
        if (!file.isFile()) return null;
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) Math.max(1024, file.length()));
            byte[] buffer = new byte[16384];
            int read;
            while ((read = input.read(buffer)) != -1) bytes.write(buffer, 0, read);
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Writes the file through a temporary one, so a crash does not leave half a file behind.
     */
    private static void write(File file, String content) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
        if (!temporary.renameTo(file)) {
            temporary.delete();
            throw new IOException("Could not write " + file);
        }
    }
}
