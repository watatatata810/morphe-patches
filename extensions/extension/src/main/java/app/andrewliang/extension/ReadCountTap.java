package app.andrewliang.extension;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * "[Chat] Tap read count to show readers": tapping "Read N" under a message in a group opens the
 * "Read by" list of "[Chat] Show who read messages" for that message.
 *
 * <p>The patch hooks the chat list adapter's {@code onBindViewHolder}: {@link #onRowBind} gets the
 * row being bound, and {@link #onRowMessage} gets the message id that LINE passes to its own read
 * count lookup for that row. A tap then knows the exact message, with no matching of text and time.
 * Rows bind on the main thread, one at a time, so the two calls pair up.
 */
public final class ReadCountTap {

    private ReadCountTap() {}

    private static final String TAG = "AndrewReadCountTap";

    /** Row view to the server id of the message that LINE last bound into it. */
    private static final Map<View, Long> rowMessages = new WeakHashMap<>();

    /** The row whose binding is in progress, between the two hooks. */
    private static View bindingRow;

    /** The ViewHolder base class to its single View field ({@code itemView}). */
    private static final Map<Class<?>, Field> itemViewFields = new HashMap<>();

    /** Called at the head of the chat list adapter's {@code onBindViewHolder}. */
    public static void onRowBind(Object holder) {
        bindingRow = null;
        try {
            if (holder == null || !LineSettings.showReaders()) return;
            View row = itemViewOf(holder);
            if (row != null) {
                rowMessages.remove(row);
                bindingRow = row;
            }
        } catch (Throwable t) {
            // No message for this row: a tap on it does nothing.
        }
    }

    /** Called just before LINE's read count lookup for the row, with the id it looks up. */
    public static void onRowMessage(long messageId) {
        View row = bindingRow;
        bindingRow = null;
        if (row != null) rowMessages.put(row, messageId);
    }

    /** Called at the head of {@code ChatHistoryActivity.onCreate}. */
    public static void attach(final Activity activity) {
        if (activity == null) return;
        try {
            new Handler(Looper.getMainLooper()).post(() -> watch(activity));
        } catch (Throwable t) {
            Log.w(TAG, "attach", t);
        }
    }

    /** Sweeps the rows on each layout pass, because the list recycles and rebinds rows. */
    private static void watch(final Activity activity) {
        int listId = ChatScreen.messageListId(activity);
        final View list = listId == 0 ? null : activity.findViewById(listId);
        if (!(list instanceof ViewGroup)) return;
        final int countId = ChatScreen.id(activity, "chat_ui_row_read_count");
        if (countId == 0) return;
        list.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                try {
                    if (!LineSettings.showReaders()) return;
                    String chatId = ChatScreen.chatIdOf(activity);
                    if (!GroupReaders.isGroup(chatId)) return;
                    sweep((ViewGroup) list, (ViewGroup) list, countId, activity, chatId);
                } catch (Throwable t) {
                    // Leave the rows as LINE drew them.
                }
            }
        });
    }

    private static void sweep(ViewGroup list, ViewGroup parent, int countId, Activity activity, String chatId) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child.getId() == countId) {
                if (!child.hasOnClickListeners()) {
                    child.setOnClickListener(v -> open(activity, list, v, chatId));
                }
            } else if (child instanceof ViewGroup) {
                sweep(list, (ViewGroup) child, countId, activity, chatId);
            }
        }
    }

    private static void open(Activity activity, ViewGroup list, View count, String chatId) {
        try {
            View row = count;
            while (row.getParent() instanceof View && row.getParent() != list) {
                row = (View) row.getParent();
            }
            Long messageId = rowMessages.get(row);
            if (messageId == null || messageId <= 0) {
                Log.w(TAG, "No bound message for the tapped row");
                return;
            }
            // "Read N" shows only under your own messages, and your account is never in the
            // read table, so there is no sender to leave out.
            GroupReaders.show(activity, chatId, messageId, null);
        } catch (Throwable t) {
            Log.w(TAG, "open", t);
        }
    }

    /**
     * The item view of a RecyclerView ViewHolder. R8 renames RecyclerView in LINE, so the field is
     * found by type: the ViewHolder base (the class just below Object) has one View field.
     */
    private static View itemViewOf(Object holder) throws IllegalAccessException {
        Class<?> base = holder.getClass();
        while (base.getSuperclass() != null && base.getSuperclass() != Object.class) {
            base = base.getSuperclass();
        }
        Field field;
        synchronized (itemViewFields) {
            if (itemViewFields.containsKey(base)) {
                field = itemViewFields.get(base);
            } else {
                field = null;
                for (Field candidate : base.getDeclaredFields()) {
                    if (candidate.getType() != View.class) continue;
                    if (field != null) {
                        field = null;
                        break;
                    }
                    field = candidate;
                }
                if (field != null) field.setAccessible(true);
                itemViewFields.put(base, field);
            }
        }
        Object view = field == null ? null : field.get(holder);
        return view instanceof View ? (View) view : null;
    }
}
