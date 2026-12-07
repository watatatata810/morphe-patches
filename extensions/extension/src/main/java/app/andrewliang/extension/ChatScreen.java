package app.andrewliang.extension;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * What a LINE chat screen ({@code ChatHistoryActivity}) shows, for the patches that add to it.
 *
 * <p>LINE starts each chat screen with a {@code ChatHistoryRequest} in its intent. The screen has no
 * {@code onNewIntent} and a standard launch mode, so one screen shows one chat for its whole life.
 * The request's {@code chatId} and {@code isGroup} fields keep their names in every version.
 */
final class ChatScreen {

    private ChatScreen() {}

    private static final String TAG = "AndrewChatScreen";

    /** The intent extra that holds the {@code ChatHistoryRequest}. */
    private static final String EXTRA_CHAT_REQUEST = "chatHistoryRequest";

    /** Chat id and group flag of each open chat screen, read once from its intent. */
    private static final Map<Activity, Object[]> chats = new WeakHashMap<>();

    /** The chat id that the screen shows, or null. */
    static String chatIdOf(Activity activity) {
        Object[] chat = chatOf(activity);
        return chat == null ? null : (String) chat[0];
    }

    /** Whether the screen shows a group or a multi-person chat. */
    static boolean isGroupOf(Activity activity) {
        Object[] chat = chatOf(activity);
        return chat != null && (Boolean) chat[1];
    }

    /** The id of the message list ({@code R.id.chathistory_message_list}), or 0. */
    static int messageListId(Context context) {
        return id(context, "chathistory_message_list");
    }

    static int id(Context context, String name) {
        return context.getResources().getIdentifier(name, "id", context.getPackageName());
    }

    private static Object[] chatOf(Activity activity) {
        if (activity == null) return null;
        synchronized (chats) {
            if (chats.containsKey(activity)) return chats.get(activity);
        }
        Object[] chat = null;
        try {
            Intent intent = activity.getIntent();
            if (intent != null) {
                intent.setExtrasClassLoader(ChatScreen.class.getClassLoader());
                Object request = intent.getParcelableExtra(EXTRA_CHAT_REQUEST);
                if (request != null) {
                    Object chatId = field(request, "chatId");
                    Object isGroup = field(request, "isGroup");
                    if (chatId != null) {
                        chat = new Object[] {chatId.toString(), Boolean.TRUE.equals(isGroup)};
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the chat from the screen's intent", t);
        }
        synchronized (chats) {
            chats.put(activity, chat);
        }
        return chat;
    }

    private static Object field(Object object, String name) throws IllegalAccessException {
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(object);
            } catch (NoSuchFieldException ignored) {
                // Look in the superclass.
            }
        }
        return null;
    }
}
