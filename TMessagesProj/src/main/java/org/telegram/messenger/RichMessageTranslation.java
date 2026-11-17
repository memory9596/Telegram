package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;
import org.telegram.tlgen.*;

import java.util.ArrayList;

/** Sends one native rich translation request without flattening the article. */
public final class RichMessageTranslation {
    private final ConnectionsManager connections;
    private final ArrayList<TLGen_RichMessage> messages = new ArrayList<>();
    private final RequestDelegate callback;
    private final String language;
    private int requestId;
    private boolean started;
    private boolean cancelled;
    private boolean completed;

    public RichMessageTranslation(int account, ArrayList<TLGen_RichMessage> sources, String language, RequestDelegate callback) {
        connections = ConnectionsManager.getInstance(account);
        this.language = language;
        this.callback = callback;
        for (TLGen_RichMessage source : sources) {
            final TLGen_RichMessage copy = TLObject.deepCopy(source, TLGen_RichMessage::TLdeserialize);
            if (copy == null) throw new IllegalArgumentException("Missing rich message");
            messages.add(copy);
        }
    }

    public static String getFloodWaitMessage(TLRPC.TL_error error) {
        if (error == null || error.text == null) return null;
        final String prefix;
        if (error.text.startsWith("FLOOD_WAIT_")) {
            prefix = "FLOOD_WAIT_";
        } else if (error.text.startsWith("FLOOD_PREMIUM_WAIT_")) {
            prefix = "FLOOD_PREMIUM_WAIT_";
        } else {
            return null;
        }
        try {
            int seconds = Math.max(1, Integer.parseInt(error.text.substring(prefix.length())));
            return LocaleController.formatString(R.string.TranslationFloodWait, LocaleController.formatDuration(seconds));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public void start(TLMethod_messages_translateRichMessage request) {
        if (started || cancelled || completed) return;
        started = true;
        boolean inline = request == null;
        if (inline) {
            request = new TLMethod_messages_translateRichMessage();
            request.flags |= TLObject.FLAG_1;
            request.to_lang = language;
            for (TLGen_RichMessage message : messages) {
                // Auto-detected entities are output-only. Strip them only from the input copy;
                // the cached source and the visible article must keep their original wrappers.
                TLGen_RichMessage input = TLObject.deepCopy(message, TLGen_RichMessage::TLdeserialize);
                stripAutoEntities(input);
                request.text.add(SendMessagesHelper.richMessageToInputRichMessage(input, null));
            }
        }
        requestId = connections.sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (cancelled || completed) return;
            requestId = 0;
            if (error != null) {
                // In particular, UNSUPPORTED must not start multiple translateText batches:
                // retrying the article would restart the successful batches and hit flood wait again.
                finish(null, error);
                return;
            }
            if (response instanceof TLGen_messages_TranslatedRichMessage) {
                ArrayList<TLGen_RichMessage> result = ((TLGen_messages_TranslatedRichMessage) response).result;
                boolean complete = result.size() == messages.size();
                for (int i = 0; complete && i < result.size(); i++) {
                    complete = result.get(i) != null && (messages.get(i).part || !result.get(i).part);
                }
                if (complete) {
                    finish(response, null);
                    return;
                }
            }
            fail();
        }), ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    private static boolean isAutoEntity(Object value) {
        return value instanceof TL_iv.textMention || value instanceof TL_iv.textHashtag ||
            value instanceof TL_iv.textBotCommand || value instanceof TL_iv.textCashtag ||
            value instanceof TL_iv.textAutoUrl || value instanceof TL_iv.textAutoEmail ||
            value instanceof TL_iv.textAutoPhone ||
            value instanceof TL_iv.textBankCard || value instanceof TL_iv.textTonAddress;
    }

    // Walk only TL schema fields, excluding UI parent links, on a private request copy.
    private static Object stripAutoEntities(Object value) {
        while (isAutoEntity(value)) value = ((TL_iv.RichText) value).text;
        if (!(value instanceof TLGen_RichMessage) && (value == null || value.getClass().getEnclosingClass() != TL_iv.class)) return value;
        for (java.lang.reflect.Field field : value.getClass().getFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || "parentRichText".equals(field.getName())) continue;
            try {
                Object child = field.get(value);
                if (child instanceof ArrayList) {
                    @SuppressWarnings("unchecked")
                    ArrayList<Object> list = (ArrayList<Object>) child;
                    for (int i = 0; i < list.size(); i++) list.set(i, stripAutoEntities(list.get(i)));
                } else {
                    Object stripped = stripAutoEntities(child);
                    if (stripped != child) field.set(value, stripped);
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        return value;
    }

    public void cancel() {
        cancelled = true;
        if (requestId != 0) {
            connections.cancelRequest(requestId, true);
            requestId = 0;
        }
    }

    private void finish(TLObject result, TLRPC.TL_error error) {
        if (cancelled || completed) return;
        completed = true;
        callback.run(result, error);
    }

    private void fail() {
        TLRPC.TL_error error = new TLRPC.TL_error();
        error.code = 500;
        error.text = "RICH_TRANSLATION_INCOMPLETE";
        finish(null, error);
    }
}
