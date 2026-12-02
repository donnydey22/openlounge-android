package com.donnydey.openlounge;

import android.content.Context;
import android.util.AttributeSet;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.WebView;

/** Production WebView: multiline textareas get a Return key (see {@link ComposerIme}). */
public class OlWebView extends WebView {
    public OlWebView(Context context) { super(context); }
    public OlWebView(Context context, AttributeSet attrs) { super(context, attrs); }
    public OlWebView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection ic = super.onCreateInputConnection(outAttrs);
        ComposerIme.applyMultilineReturn(outAttrs);
        return ic;
    }
}
