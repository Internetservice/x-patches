/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.settings;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toolbar;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import app.xpatches.extension.twitter.Utils;
import app.xpatches.extension.twitter.patches.savedposts.SavedPosts;
import app.xpatches.extension.twitter.patches.savedposts.SavedPostsPatch;

/**
 * The list of the saved posts, newest first. A post opens in X, which shows the saved copy
 * if it no longer has the post.
 */
final class SavedPostsView {
    private final Context context;
    private final Dialog dialog;
    private final Runnable onOpen;
    private final SavedPosts posts;
    private final boolean night;
    private final int textPrimary;
    private final int textSecondary;
    private final Toolbar toolbar;
    private final TextView empty;
    private final List<SavedPosts.Item> items = new ArrayList<>();
    private final Adapter adapter = new Adapter();
    private boolean goneOnly;

    /**
     * @param context A themed context, see {@link SettingsView#themedContext(Context)}.
     * @param onOpen  Called when a post is opened in X, to get the settings out of its way.
     */
    static void show(Context context, SavedPosts posts, Runnable onOpen) {
        new SavedPostsView(context, posts, onOpen).dialog.show();
    }

    private SavedPostsView(Context context, SavedPosts posts, Runnable onOpen) {
        this.context = context;
        this.posts = posts;
        this.onOpen = onOpen;
        night = SettingsView.isNight(context);
        textPrimary = SettingsView.resolveColor(context, android.R.attr.textColorPrimary, night ? Color.WHITE : Color.BLACK);
        textSecondary = SettingsView.resolveColor(context, android.R.attr.textColorSecondary, night ? 0xFFB0B0B0 : 0xFF666666);
        int background = SettingsView.resolveColor(context, android.R.attr.colorBackground, night ? Color.BLACK : Color.WHITE);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(background);

        dialog = new Dialog(context, SettingsView.theme(night));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        toolbar = new Toolbar(context);
        toolbar.setTitle("Saved posts");
        toolbar.setTitleTextColor(textPrimary);
        toolbar.setSubtitleTextColor(textSecondary);
        toolbar.setBackgroundColor(background);
        toolbar.setNavigationIcon(new SettingsView.BackArrowDrawable(textPrimary, dp(2)));
        toolbar.setNavigationContentDescription("Back");
        toolbar.setNavigationOnClickListener(v -> dialog.dismiss());
        toolbar.getMenu().add("Only posts X no longer has").setCheckable(true).setOnMenuItemClickListener(item -> {
            goneOnly = !goneOnly;
            item.setChecked(goneOnly);
            reload();
            return true;
        });
        toolbar.getMenu().add("Delete all saved posts").setOnMenuItemClickListener(item -> {
            confirm("Delete all saved posts?", "The copies and their media are removed from this device. Your likes and bookmarks on X stay as they are.", () -> {
                posts.deleteAll();
                reload();
            });
            return true;
        });
        root.addView(toolbar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        empty = new TextView(context);
        empty.setTextColor(textSecondary);
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(32), dp(48), dp(32), dp(48));
        root.addView(empty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ListView list = new ListView(context);
        list.setAdapter(adapter);
        list.setDividerHeight(0);
        list.setClipToPadding(false);
        list.setOnItemClickListener((parent, view, position, id) -> open(items.get(position), false));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            actions(items.get(position));
            return true;
        });
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), 0);
            list.setPadding(0, 0, 0, insets.getSystemWindowInsetBottom());
            return insets;
        });

        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            SettingsDialog.styleSystemBars(window, night);
        }
        reload();
    }

    private void reload() {
        List<SavedPosts.Item> all = posts.list();
        Collections.sort(all, (a, b) -> Long.compare(b.savedAt, a.savedAt));
        items.clear();
        for (SavedPosts.Item item : all) {
            if (!goneOnly || item.deleted || item.missing || item.lost != 0) items.add(item);
        }
        adapter.notifyDataSetChanged();

        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        empty.setText(goneOnly
                ? "X still has every post that is saved."
                : "Nothing saved yet.\n\nPosts are saved when you like or bookmark them, and as you scroll through your Likes and Bookmarks.");

        String count = all.size() == 1 ? "1 post" : all.size() + " posts";
        toolbar.setSubtitle(count);
        // Adding up the files takes a moment.
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String size = Formatter.formatShortFileSize(context, posts.size());
            main.post(() -> toolbar.setSubtitle(count + " · " + size));
        }, "xpatches-saved-size").start();
    }

    /**
     * Opens the post in X.
     *
     * @param copy If the saved copy is shown although X still has the post.
     */
    private void open(SavedPosts.Item item, boolean copy) {
        try {
            if (copy) posts.showCopyOnce(item.id);
            String user = item.screenName.isEmpty() ? "i" : item.screenName;
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://x.com/" + user + "/status/" + item.id));
            intent.setPackage(context.getPackageName());
            // A link from outside opens the home timeline with the post put into it. A link
            // X follows itself opens the post, which is where a copy can take its place.
            intent.putExtra("com.x.deeplink.EXTRA_INTERNAL_DEEPLINK", true);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            dialog.dismiss();
            onOpen.run();
        } catch (Exception e) {
            android.util.Log.e(Utils.LOG_TAG, "Could not open post " + item.id, e);
        }
    }

    private void actions(SavedPosts.Item item) {
        String[] labels = {"Open", "Open the saved copy", "Delete the saved copy"};
        new AlertDialog.Builder(context, alertTheme())
                .setItems(labels, (choice, which) -> {
                    if (which == 0) {
                        open(item, false);
                    } else if (which == 1) {
                        open(item, true);
                    } else {
                        confirm("Delete the saved copy?", "The copy and its media are removed from this device.", () -> {
                            posts.delete(item.id);
                            reload();
                        });
                    }
                })
                .show();
    }

    private void confirm(String title, String message, Runnable onConfirmed) {
        new AlertDialog.Builder(context, alertTheme())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("Delete", (choice, which) -> onConfirmed.run())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private int alertTheme() {
        return night ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
    }

    private int dp(int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.getResources().getDisplayMetrics());
    }

    /**
     * @return What is known about the copy: why it is saved, if X still has the post, and
     * what was saved with it.
     */
    private static String state(SavedPosts.Item item) {
        List<String> parts = new ArrayList<>();
        if (!item.matches) parts.add("Kept");
        if (item.deleted) {
            parts.add("Deleted");
        } else if (item.missing) {
            parts.add("Unavailable");
        } else if (item.lost == SavedPosts.MEDIA) {
            parts.add("Media gone");
        } else if (item.lost == SavedPosts.QUOTE) {
            parts.add("Quoted post gone");
        } else if (item.lost != 0) {
            parts.add("Media and quoted post gone");
        }
        if (item.manual) parts.add("Saved by hand");
        if (item.liked) parts.add("Liked");
        if (item.bookmarked) parts.add("Bookmarked");
        if (item.media > 0) parts.add(item.media == 1 ? "1 file" : item.media + " files");
        if (item.replies) parts.add("Replies");
        return TextUtils.join(" · ", parts);
    }

    private final class Adapter extends BaseAdapter {
        private final DateFormat date = DateFormat.getDateInstance(DateFormat.MEDIUM);

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row = (LinearLayout) convertView;
            if (row == null) {
                row = new LinearLayout(context);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(16), dp(12), dp(16), dp(12));
                for (int i = 0; i < 3; i++) {
                    TextView line = new TextView(context);
                    line.setTextSize(TypedValue.COMPLEX_UNIT_SP, i == 1 ? 16 : 14);
                    line.setTextColor(i == 1 ? textPrimary : textSecondary);
                    line.setEllipsize(TextUtils.TruncateAt.END);
                    line.setMaxLines(i == 1 ? 3 : 1);
                    if (i > 0) line.setPadding(0, dp(2), 0, 0);
                    row.addView(line);
                }
            }

            SavedPosts.Item item = items.get(position);
            String author = item.name.isEmpty() ? "Post " + item.id : item.name + " @" + item.screenName;
            String written = item.createdAt > 0 ? " · " + date.format(new Date(item.createdAt)) : "";
            ((TextView) row.getChildAt(0)).setText(author + written);
            TextView text = (TextView) row.getChildAt(1);
            text.setText(item.text);
            text.setVisibility(item.text.isEmpty() ? View.GONE : View.VISIBLE);
            TextView state = (TextView) row.getChildAt(2);
            state.setText(state(item));
            // Posts X no longer has stand out.
            state.setTextColor(item.deleted || item.missing || item.lost != 0 ? 0xFFE0245E : textSecondary);
            return row;
        }
    }
}
