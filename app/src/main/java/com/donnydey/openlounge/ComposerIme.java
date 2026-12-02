package com.donnydey.openlounge;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

/**
 * Chat composers in the WebView are multiline textareas inside a &lt;form&gt;. Android IME then
 * shows a Send action key even when the page wants a Return key. Strip IME_ACTION_SEND on
 * multiline text and keep TYPE_TEXT_FLAG_MULTI_LINE + CAP_SENTENCES so Enter inserts a newline.
 * Single-line fields (search, auth) are left alone. iOS is unchanged (this is Android-only).
 */
public final class ComposerIme {
    private ComposerIme() {}

    public static void applyMultilineReturn(EditorInfo outAttrs) {
        if (outAttrs == null) return;
        int cls = outAttrs.inputType & InputType.TYPE_MASK_CLASS;
        boolean multiline = (outAttrs.inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0;
        if (cls != InputType.TYPE_CLASS_TEXT || !multiline) return;
        outAttrs.inputType |= InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        int action = outAttrs.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (action == EditorInfo.IME_ACTION_SEND) {
            outAttrs.imeOptions = (outAttrs.imeOptions & ~EditorInfo.IME_MASK_ACTION)
                    | EditorInfo.IME_ACTION_NONE
                    | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        }
    }
}
