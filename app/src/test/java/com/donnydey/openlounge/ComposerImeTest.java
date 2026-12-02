package com.donnydey.openlounge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ComposerImeTest {
    @Test public void multilineSendBecomesReturnWithCapSentences() {
        EditorInfo info = new EditorInfo();
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        info.imeOptions = EditorInfo.IME_ACTION_SEND;
        ComposerIme.applyMultilineReturn(info);
        assertEquals(EditorInfo.IME_ACTION_NONE, info.imeOptions & EditorInfo.IME_MASK_ACTION);
        assertTrue((info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0);
        assertTrue((info.inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0);
        assertTrue((info.inputType & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0);
    }

    @Test public void singleLineSearchIsUnchanged() {
        EditorInfo info = new EditorInfo();
        info.inputType = InputType.TYPE_CLASS_TEXT;
        info.imeOptions = EditorInfo.IME_ACTION_SEARCH;
        ComposerIme.applyMultilineReturn(info);
        assertEquals(EditorInfo.IME_ACTION_SEARCH, info.imeOptions & EditorInfo.IME_MASK_ACTION);
        assertFalse((info.inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0);
    }

    @Test public void multilineDoneIsUnchanged() {
        EditorInfo info = new EditorInfo();
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        info.imeOptions = EditorInfo.IME_ACTION_DONE;
        ComposerIme.applyMultilineReturn(info);
        assertEquals(EditorInfo.IME_ACTION_DONE, info.imeOptions & EditorInfo.IME_MASK_ACTION);
        assertTrue((info.inputType & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0);
    }

    @Test public void nullSafe() { ComposerIme.applyMultilineReturn(null); }
}
