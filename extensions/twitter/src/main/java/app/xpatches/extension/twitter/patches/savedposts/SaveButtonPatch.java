/*
 * Part of X Patches - https://github.com/Internetservice/x-patches
 * Licensed under the GNU General Public License v3.0.
 */

package app.xpatches.extension.twitter.patches.savedposts;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.xpatches.extension.twitter.Utils;
import app.xpatches.extension.twitter.XLog;
import app.xpatches.extension.twitter.settings.Settings;

/**
 * A button in the row of actions under a post, left of the bookmark button, that saves a
 * copy of the post without liking or bookmarking it.
 * <p>
 * The row is made from a list of entries, each with the kind of action it is, and X draws an
 * entry by its kind. The button is an entry of a kind X has but never puts into the row: one
 * kind while the post is not saved by hand and another while it is. The entry is put into
 * the list where the presenter of the row hands it out, it is drawn the way X draws the
 * bookmark button, with another icon and name, and a tap on it never reaches X.
 */
@SuppressWarnings("unused")
public final class SaveButtonPatch {
    /** The kinds of the button, by the names X gives them. Pinning is an action of the post menu. */
    private static final String KIND_SAVE = "Pin";
    private static final String KIND_SAVED = "Unpin";
    private static final String KIND_BOOKMARK = "AddToBookmarks";
    private static final String KIND_BOOKMARKED = "RemoveFromBookmarks";

    private static final int SAVE = 0;
    private static final int SAVED = 1;
    private static final int BOOKMARK = 2;
    private static final int BOOKMARKED = 3;

    private static final int NOT_DRAWING = 0;
    private static final int DRAWING_SAVE = 1;
    private static final int DRAWING_SAVED = 2;

    /** The entries and the presenter the calls of one hook go by, as each call takes one value. */
    private static final ThreadLocal<Object> ENTRIES = new ThreadLocal<>();
    private static final ThreadLocal<Object> PRESENTER = new ThreadLocal<>();
    /** What the button that is being drawn is: another action, or the save button in one of its states. */
    private static final ThreadLocal<int[]> DRAWING = new ThreadLocal<>();

    /** The ids of the posts of the presenters, which stay the same for a presenter. */
    private static final Map<Object, String> POST_IDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Pattern DIGITS = Pattern.compile("\\d{6,}");
    /** If the classes of the things X knows about posts are posts, see {@link #isPost(Object)}. */
    private static final Map<Class<?>, Boolean> POST_CLASSES = Collections.synchronizedMap(new HashMap<>());
    /** The field of an event that holds the entry it is about, null for the events without one. */
    private static final Map<Class<?>, Field> EVENT_ENTRIES = Collections.synchronizedMap(new HashMap<>());

    /** The kinds of the save button and of the bookmark button, null until they are looked up. */
    private static volatile Enum<?>[] kinds;
    private static boolean kindsFailed;

    /** A state of the UI toolkit that the presenters read, so a change of it has the rows made again. */
    private static volatile Object refreshState;
    private static int refreshCount;

    /** The icons of the messages, by the names X gives them. The first is the one of a post that was bookmarked. */
    private static final String ICON_DONE = "CheckmarkCircle";
    private static final String ICON_DELETED = "Trashcan";
    private static final String ICON_COPY = "Incoming";

    /** What a message of X is made and shown with, see {@link #showMessage(Object, String, String)}. */
    private static Class<?> messageClass;
    private static Constructor<?> textConstructor;
    private static Constructor<?> iconConstructor;
    private static Constructor<?> messageConstructor;
    private static Object noContext;
    private static Field notifierField;
    private static Method showMethod;
    private static boolean messageFailed;

    private static volatile Class<?> entryClass;
    private static Field kindField;
    private static Object saveEntry;
    private static Object savedEntry;
    private static Object saveIcon;
    private static Object savedIcon;
    private static boolean failed;

    private SaveButtonPatch() {
    }

    /**
     * @return If this patch was included during patching. Modified during patching.
     */
    public static boolean isPatchIncluded() {
        return false;
    }

    /**
     * @return The name of the class of the kinds of actions. Modified during patching.
     */
    public static String kindClassName() {
        return "";
    }

    /**
     * @return The names of the classes of a text, of an icon and of a message that X shows,
     * separated by a bar. Modified during patching.
     */
    public static String messageClassNames() {
        return "";
    }

    private static boolean enabled() {
        return isPatchIncluded() && Settings.SAVE_BUTTON.get() && Settings.SAVE_POSTS.get();
    }

    /**
     * @return The kinds, indexed by {@link #SAVE}, {@link #SAVED}, {@link #BOOKMARK} and
     * {@link #BOOKMARKED}, or null if X does not have them.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Enum<?>[] kinds() {
        Enum<?>[] known = kinds;
        if (known != null) return known;
        synchronized (SaveButtonPatch.class) {
            if (kinds != null || kindsFailed) return kinds;
            try {
                Class type = Class.forName(kindClassName(), true, SaveButtonPatch.class.getClassLoader());
                kinds = new Enum<?>[]{
                        Enum.valueOf(type, KIND_SAVE), Enum.valueOf(type, KIND_SAVED),
                        Enum.valueOf(type, KIND_BOOKMARK), Enum.valueOf(type, KIND_BOOKMARKED),
                };
            } catch (Throwable e) {
                kindsFailed = true;
                XLog.e("The save button could not find the kinds of actions", e);
            }
            return kinds;
        }
    }

    // region The entry

    /**
     * Injection point. Takes the entries of a row, for {@link #entries(Object)}.
     */
    public static void stashEntries(Object entries) {
        ENTRIES.set(entries);
    }

    /**
     * Injection point.
     *
     * @return The state the presenters read, or null before the first one made it.
     */
    public static Object refreshState() {
        return refreshState;
    }

    /**
     * Injection point.
     *
     * @return The value the state of {@link #refreshState()} is made with.
     */
    public static Object refreshSeed() {
        return 0;
    }

    /**
     * Injection point.
     */
    public static void setRefreshState(Object state) {
        refreshState = state;
    }

    /**
     * Injection point.
     *
     * @param presenter The presenter of the row, which has the post.
     * @return The entries of the row, with the button left of the bookmark button.
     */
    @SuppressWarnings("unchecked")
    public static Iterable<Object> entries(Object presenter) {
        Object original = ENTRIES.get();
        ENTRIES.remove();
        try {
            if (!enabled() || failed || !(original instanceof List)) return (Iterable<Object>) original;
            Enum<?>[] kinds = kinds();
            if (kinds == null) return (Iterable<Object>) original;
            List<Object> entries = (List<Object>) original;
            int bookmark = -1;
            for (int i = 0; i < entries.size(); i++) {
                Object kind = kindOf(entries.get(i));
                if (kind == kinds[SAVE] || kind == kinds[SAVED]) return entries;
                if (bookmark < 0 && (kind == kinds[BOOKMARK] || kind == kinds[BOOKMARKED])) bookmark = i;
            }
            if (bookmark < 0) return entries;
            String post = postId(presenter);
            if (post == null) return entries;

            SavedPosts posts = SavedPostsPatch.storage();
            boolean saved = posts != null && posts.isSavedByHand(post);
            List<Object> withButton = new ArrayList<>(entries);
            withButton.add(bookmark, entry(entries.get(bookmark), kinds, saved));
            return withButton;
        } catch (Throwable e) {
            failed = true;
            XLog.e("The save button could not be added", e);
            return (Iterable<Object>) original;
        }
    }

    private static Object kindOf(Object entry) throws IllegalAccessException {
        if (kindField == null || kindField.getDeclaringClass() != entry.getClass()) {
            for (Field field : entry.getClass().getDeclaredFields()) {
                if (field.getType().isEnum() && !Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    kindField = field;
                    entryClass = entry.getClass();
                }
            }
        }
        return kindField.get(entry);
    }

    /**
     * @return The entry of the button: an entry like any other, of one of the two kinds.
     */
    private static Object entry(Object other, Enum<?>[] kinds, boolean saved) throws ReflectiveOperationException {
        if (saveEntry == null) {
            for (Constructor<?> constructor : other.getClass().getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length != 3 || !types[0].isEnum() || types[1] != Long.class || types[2] != boolean.class) continue;
                constructor.setAccessible(true);
                savedEntry = constructor.newInstance(kinds[SAVED], null, true);
                saveEntry = constructor.newInstance(kinds[SAVE], null, true);
            }
            if (saveEntry == null) throw new NoSuchMethodException("No constructor for an entry in " + other.getClass());
        }
        return saved ? savedEntry : saveEntry;
    }

    /**
     * @return The id of the post of the presenter. The presenter has the post, or something
     * that has it, and a post has an id.
     */
    private static String postId(Object presenter) {
        if (presenter == null) return null;
        String known = POST_IDS.get(presenter);
        if (known != null) return known.isEmpty() ? null : known;
        String id = null;
        try {
            List<Object> models = new ArrayList<>();
            for (Field field : presenter.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                field.setAccessible(true);
                Object value = field.get(presenter);
                if (!isModel(value)) continue;
                id = idOf(value);
                if (id != null) break;
                models.add(value);
            }
            for (int i = 0; id == null && i < models.size(); i++) id = idOf(postIn(models.get(i)));
        } catch (Throwable e) {
            XLog.w("The save button could not find the post of a row: " + e);
        }
        POST_IDS.put(presenter, id == null ? "" : id);
        return id;
    }

    private static boolean isModel(Object value) {
        return value != null && value.getClass().getName().startsWith("com.x.models.");
    }

    /**
     * @return If the object is a post, by what it calls itself and that it has an id.
     */
    private static boolean isPost(Object value) {
        Class<?> type = value.getClass();
        Boolean known = POST_CLASSES.get(type);
        if (known != null) return known;
        boolean post = false;
        try {
            type.getMethod("getId");
            String text = value.toString();
            int end = text.indexOf('(');
            post = end > 0 && text.substring(0, end).endsWith("Post");
        } catch (Throwable ignored) {
        }
        POST_CLASSES.put(type, post);
        return post;
    }

    /**
     * @return The first part of the object that is a post, or null.
     */
    private static Object postIn(Object model) throws IllegalAccessException {
        for (Field field : model.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
            field.setAccessible(true);
            Object value = field.get(model);
            if (isModel(value) && isPost(value)) return value;
        }
        return null;
    }

    /**
     * @return The id of the post, or null if the object is not a post. The id of a repost is
     * the one of the post it reposts, which is the one the row shows and its buttons act on.
     */
    private static String idOf(Object post) {
        try {
            if (!isModel(post) || !isPost(post)) return null;
            Matcher matcher = DIGITS.matcher(String.valueOf(post.getClass().getMethod("getId").invoke(post)));
            return matcher.find() ? matcher.group() : null;
        } catch (Throwable e) {
            return null;
        }
    }

    // endregion

    // region Taps

    /**
     * Injection point. Takes the presenter an event is for, for {@link #onEvent(Object)}.
     */
    public static void eventPresenter(Object presenter) {
        PRESENTER.set(presenter);
    }

    /**
     * Injection point.
     *
     * @param event What happened in the row: a tap on an entry, a long press, and more.
     * @return If the event was about the button, so X is not to handle it.
     */
    public static boolean onEvent(Object event) {
        Object presenter = PRESENTER.get();
        PRESENTER.remove();
        try {
            Enum<?>[] kinds = SaveButtonPatch.kinds;
            if (kinds == null || event == null || entryClass == null) return false;
            Object entry = entryOf(event);
            if (entry == null) return false;
            Object kind = kindOf(entry);
            if (kind != kinds[SAVE] && kind != kinds[SAVED]) return false;
            // The other events of an entry, such as a press, come with a tap and are not acted on.
            if (event.toString().startsWith("DidClickInlineActionEntry(")) toggle(presenter);
            return true;
        } catch (Throwable e) {
            XLog.e("The save button failed", e);
            return false;
        }
    }

    private static Object entryOf(Object event) throws IllegalAccessException {
        Class<?> type = event.getClass();
        if (!EVENT_ENTRIES.containsKey(type)) {
            Field found = null;
            for (Field candidate : type.getDeclaredFields()) {
                if (candidate.getType() == entryClass && !Modifier.isStatic(candidate.getModifiers())) {
                    candidate.setAccessible(true);
                    found = candidate;
                }
            }
            EVENT_ENTRIES.put(type, found);
        }
        Field field = EVENT_ENTRIES.get(type);
        return field == null ? null : field.get(event);
    }

    private static void toggle(Object presenter) {
        String post = postId(presenter);
        SavedPosts posts = SavedPostsPatch.storage();
        int result = post == null || posts == null ? SavedPosts.BY_HAND_FAILED : posts.toggleSavedByHand(post);
        String message;
        String icon;
        // If the message only says what the button shows as well.
        boolean shown;
        switch (result) {
            case SavedPosts.BY_HAND_SAVED:
                message = "Saved a copy of the post";
                icon = ICON_DONE;
                shown = true;
                break;
            case SavedPosts.BY_HAND_PENDING:
                // The copy is made from the post as X sends it, which the app asks for with the replies.
                shown = Settings.SAVE_POST_REPLIES.get();
                message = shown ? "Saving a copy of the post" : "Open the post once to save a copy of it";
                icon = shown ? ICON_DONE : ICON_COPY;
                break;
            case SavedPosts.BY_HAND_REMOVED:
                message = "Deleted the saved copy";
                icon = ICON_DELETED;
                shown = true;
                break;
            case SavedPosts.BY_HAND_KEPT:
                message = "The copy stays, the post is liked or bookmarked";
                icon = ICON_COPY;
                shown = false;
                break;
            default:
                message = "Could not save this post";
                icon = ICON_COPY;
                shown = false;
        }
        onMainThread(() -> {
            // Said the way X says that a post was bookmarked. Where that is not possible, only
            // what the button does not show is said another way.
            if (!showMessage(presenter, message, icon) && !shown) {
                Context context = Utils.getContext();
                if (context != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
            }
            refresh();
        });
    }

    /**
     * Shows a message of X, the kind it shows when a post is bookmarked: a text with an icon,
     * shown by what the presenter of the row shows its own messages with.
     *
     * @param icon The name X gives the icon.
     * @return If the message was handed to X.
     */
    private static boolean showMessage(Object presenter, String text, String icon) {
        if (messageFailed || presenter == null) return false;
        try {
            if (messageConstructor == null) {
                String[] names = messageClassNames().split("\\|");
                if (names.length != 3) {
                    messageFailed = true;
                    return false;
                }
                ClassLoader loader = SaveButtonPatch.class.getClassLoader();
                Class<?> textClass = Class.forName(names[0], true, loader);
                Class<?> iconClass = Class.forName(names[1], true, loader);
                messageClass = Class.forName(names[2], true, loader);
                textConstructor = textClass.getDeclaredConstructor(String.class);
                textConstructor.setAccessible(true);
                for (Constructor<?> constructor : iconClass.getDeclaredConstructors()) {
                    Class<?>[] types = constructor.getParameterTypes();
                    if (types.length != 2 || !types[0].isEnum() || types[1] != boolean.class) continue;
                    constructor.setAccessible(true);
                    iconConstructor = constructor;
                }
                // The constructor that takes which of its values are left to their defaults: all but the text and the icon.
                Constructor<?> found = null;
                for (Constructor<?> constructor : messageClass.getDeclaredConstructors()) {
                    Class<?>[] types = constructor.getParameterTypes();
                    int count = types.length;
                    if (count < 4 || count > 31 || types[count - 1] != int.class || types[count - 2] != String.class) continue;
                    if (!types[0].isAssignableFrom(textClass) || !types[1].isAssignableFrom(iconClass)) continue;
                    constructor.setAccessible(true);
                    found = constructor;
                }
                Class<?> emptyContext = Class.forName("kotlin.coroutines.EmptyCoroutineContext", true, loader);
                for (Field field : emptyContext.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) || field.getType() != emptyContext) continue;
                    field.setAccessible(true);
                    noContext = field.get(null);
                }
                if (iconConstructor == null || found == null || noContext == null) throw new NoSuchMethodException("The parts of a message were not found");
                messageConstructor = found;
            }

            // What shows the messages is the part of the presenter that takes a message and what to go on with.
            Class<?> presenterClass = presenter.getClass();
            if (notifierField == null || notifierField.getDeclaringClass() != presenterClass) {
                notifierField = null;
                for (Field field : presenterClass.getDeclaredFields()) {
                    Class<?> type = field.getType();
                    if (!type.isInterface() || Modifier.isStatic(field.getModifiers())) continue;
                    for (Method method : type.getDeclaredMethods()) {
                        Class<?>[] types = method.getParameterTypes();
                        if (!Modifier.isStatic(method.getModifiers()) || types.length != 3 || types[0] != type || types[1] != messageClass
                                || !types[2].getName().equals("kotlin.coroutines.Continuation")) continue;
                        method.setAccessible(true);
                        field.setAccessible(true);
                        showMethod = method;
                        notifierField = field;
                    }
                }
                if (notifierField == null) throw new NoSuchFieldException("Nothing in " + presenterClass.getName() + " shows messages");
            }
            Object notifier = notifierField.get(presenter);
            if (notifier == null) return false;

            Class<?>[] types = messageConstructor.getParameterTypes();
            Object[] values = new Object[types.length];
            values[0] = textConstructor.newInstance(text);
            values[1] = iconConstructor.newInstance(iconNamed(iconConstructor.getParameterTypes()[0], icon), false);
            values[types.length - 1] = (1 << (types.length - 1)) - 1 & ~3;
            Object message = messageConstructor.newInstance(values);

            // X waits for what the user does with the message, which is of no use here.
            Class<?> continuationClass = showMethod.getParameterTypes()[2];
            Object context = noContext;
            Object continuation = Proxy.newProxyInstance(continuationClass.getClassLoader(), new Class<?>[]{continuationClass}, (proxy, method, arguments) -> {
                if (method.getDeclaringClass() == Object.class) {
                    switch (method.getName()) {
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == arguments[0];
                        default:
                            return "The message of the save button";
                    }
                }
                return method.getReturnType() == void.class ? null : context;
            });
            showMethod.invoke(null, notifier, message, continuation);
            return true;
        } catch (Throwable e) {
            messageFailed = true;
            XLog.e("The save button could not show a message", e);
            return false;
        }
    }

    /**
     * @return The icon X has under the name, or the one it shows for a post that was bookmarked.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object iconNamed(Class<?> icons, String name) {
        try {
            return Enum.valueOf((Class) icons, name);
        } catch (IllegalArgumentException e) {
            return Enum.valueOf((Class) icons, ICON_DONE);
        }
    }

    /**
     * The setting of the button was changed: the rows that are on a screen are made again.
     */
    public static void settingChanged() {
        if (isPatchIncluded()) onMainThread(SaveButtonPatch::refresh);
    }

    private static void onMainThread(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else new Handler(Looper.getMainLooper()).post(action);
    }

    /**
     * Changes the state the presenters read, so the rows show the button as it is now.
     */
    private static void refresh() {
        Object state = refreshState;
        if (state == null) return;
        try {
            for (Method method : state.getClass().getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 1 && types[0] == Object.class && method.getReturnType() == void.class
                        && !Modifier.isStatic(method.getModifiers()) && method.getDeclaringClass() != Object.class) {
                    method.invoke(state, ++refreshCount);
                    return;
                }
            }
        } catch (Throwable e) {
            XLog.w("The save button could not be shown anew: " + e);
        }
    }

    // endregion

    // region Drawing

    private static void drawing(int what) {
        int[] drawing = DRAWING.get();
        if (drawing == null) {
            drawing = new int[1];
            DRAWING.set(drawing);
        }
        drawing[0] = what;
    }

    private static int drawing() {
        int[] drawing = DRAWING.get();
        return drawing == null ? NOT_DRAWING : drawing[0];
    }

    /**
     * Injection point, where X looks up how to draw a kind of action.
     *
     * @return The number of the kind to draw the action as: the one of the bookmark button
     * for the save button, in the state that goes with it.
     */
    public static int ordinal(Object kind) {
        Enum<?>[] kinds = kinds();
        if (kinds != null) {
            if (kind == kinds[SAVE]) {
                drawing(DRAWING_SAVE);
                return kinds[BOOKMARK].ordinal();
            }
            if (kind == kinds[SAVED]) {
                drawing(DRAWING_SAVED);
                return kinds[BOOKMARKED].ordinal();
            }
        }
        drawing(NOT_DRAWING);
        return ((Enum<?>) kind).ordinal();
    }

    /**
     * Injection point, where X compares the kind it draws with the one of a bookmarked post.
     *
     * @param bookmarked The kind of the bookmark button of a bookmarked post.
     * @param kind       The kind that is drawn.
     * @return The kind to compare with: the one that is drawn if it is the one of a saved
     * post, so its button is drawn the way the button of a bookmarked post is.
     */
    public static Object selectedKind(Object bookmarked, Object kind) {
        Enum<?>[] kinds = kinds();
        if (kinds != null) {
            if (kind == kinds[SAVED]) {
                drawing(DRAWING_SAVED);
                return kind;
            }
            if (kind == kinds[SAVE]) {
                drawing(DRAWING_SAVE);
                return bookmarked;
            }
        }
        drawing(NOT_DRAWING);
        return bookmarked;
    }

    /**
     * Injection point, where the drawing of an icon starts, of whichever action.
     */
    public static void notDrawing() {
        drawing(NOT_DRAWING);
    }

    /**
     * Injection point, where X takes the icon of an action.
     *
     * @return The icon of the save button while that is drawn: an icon is the number of a drawable.
     */
    public static Object icon(Object original) {
        int drawing = drawing();
        if (drawing == NOT_DRAWING || original == null) return original;
        try {
            if (saveIcon == null) {
                Context context = Utils.getContext();
                if (context == null) return original;
                int stroke = context.getResources().getIdentifier("ic_vector_incoming_stroke", "drawable", context.getPackageName());
                int fill = context.getResources().getIdentifier("ic_vector_incoming_fill", "drawable", context.getPackageName());
                if (stroke == 0 || fill == 0) return original;
                Constructor<?> constructor = original.getClass().getDeclaredConstructor(int.class);
                constructor.setAccessible(true);
                savedIcon = constructor.newInstance(fill);
                saveIcon = constructor.newInstance(stroke);
            }
            return drawing == DRAWING_SAVED ? savedIcon : saveIcon;
        } catch (Throwable e) {
            return original;
        }
    }

    /**
     * Injection point, where X takes the name of an action for the screen reader.
     */
    public static String label(String original) {
        int drawing = drawing();
        return drawing == DRAWING_SAVE ? "Save a copy" : drawing == DRAWING_SAVED ? "Delete the saved copy" : original;
    }

    // endregion
}
