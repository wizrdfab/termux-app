package com.termux.view;

import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;

import androidx.annotation.RequiresApi;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;

import java.util.Arrays;

/**
 * Keeps one display list ({@link RenderNode}) per visible terminal row, so a frame only re-draws
 * the rows whose text, colors, cursor or selection changed since that row was last drawn; all
 * other rows replay their recorded drawing unchanged. A spinner or clock that updates a single
 * line therefore costs one row of drawing instead of the whole screen.
 *
 * Rows are compared exactly (every char, every style cell, cursor column, selection columns,
 * cursor style, reverse video); anything that affects all rows (renderer/font, width, columns,
 * row count, palette) drops every recording. Rows showing terminal bitmaps are re-drawn every
 * frame since the bitmap content can change without the cell styles changing.
 */
@RequiresApi(29)
final class TerminalRowCache {

    private RenderNode[] mNodes = new RenderNode[0];
    private boolean[] mValid = new boolean[0];
    private char[][] mText = new char[0][];
    private int[] mTextLength = new int[0];
    private long[][] mStyle = new long[0][];
    /** Per row: cursor column, selection start, selection end, cursor style | reverse video flag. */
    private int[][] mState = new int[0][];

    private TerminalRenderer mRenderer;
    private int mWidth = -1;
    private int mColumns = -1;
    private int[] mPalette;

    void draw(TerminalRenderer renderer, TerminalEmulator emulator, Canvas canvas, int topRow, int width,
              int selY1, int selY2, int selX1, int selX2) {
        final int rows = emulator.mRows;
        final int columns = emulator.mColumns;
        final int[] palette = emulator.mColors.mCurrentColors;

        if (rows != mNodes.length) allocate(rows);
        if (renderer != mRenderer || width != mWidth || columns != mColumns || !Arrays.equals(palette, mPalette)) {
            mRenderer = renderer;
            mWidth = width;
            mColumns = columns;
            mPalette = palette.clone();
            Arrays.fill(mValid, false);
        }

        final boolean reverseVideo = emulator.isReverseVideo();
        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        final TerminalBuffer screen = emulator.getScreen();
        final int cursorRow = emulator.getCursorRow();
        final int cursorCol = emulator.getCursorCol();
        final boolean cursorVisible = emulator.shouldCursorBeVisible();
        final int flags = emulator.getCursorStyle() | (reverseVideo ? 0x100 : 0);
        final int lineSpacing = renderer.mFontLineSpacing;

        for (int i = 0; i < rows; i++) {
            final int row = topRow + i;
            // Same cursor and selection columns as TerminalRenderer computes for this row.
            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selY1 && row <= selY2) {
                if (row == selY1) selx1 = selX1;
                selx2 = (row == selY2) ? selX2 : columns;
            }
            final TerminalRow line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));

            final RenderNode node = mNodes[i];
            // hasDisplayList() is false when Android dropped the recording (screen off, memory
            // trim, window hidden): then the row must be drawn again even if it did not change.
            if (!mValid[i] || !node.hasDisplayList() || !sameRow(i, line, columns, cursorX, selx1, selx2, flags)) {
                mValid[i] = saveRow(i, line, columns, cursorX, selx1, selx2, flags);
                // The row draws a little below its own line (text descent), so the node is two
                // lines tall and does not clip; drawing is identical to a full-screen render.
                node.setPosition(0, i * lineSpacing, width, (i + 2) * lineSpacing);
                node.setClipToBounds(false);
                final RecordingCanvas recordingCanvas = node.beginRecording(width, 2 * lineSpacing);
                try {
                    renderer.renderRows(emulator, recordingCanvas, row, row, row + 1, selY1, selY2, selX1, selX2, false);
                } finally {
                    node.endRecording();
                }
            }
            canvas.drawRenderNode(node);
        }
    }

    /** Drop all recordings (view detached). */
    void release() {
        for (RenderNode node : mNodes) node.discardDisplayList();
        Arrays.fill(mValid, false);
    }

    private void allocate(int rows) {
        release();
        mNodes = new RenderNode[rows];
        for (int i = 0; i < rows; i++) mNodes[i] = new RenderNode("TerminalRow" + i);
        mValid = new boolean[rows];
        mText = new char[rows][];
        mTextLength = new int[rows];
        mStyle = new long[rows][];
        mState = new int[rows][];
    }

    private boolean sameRow(int i, TerminalRow line, int columns, int cursorX, int selx1, int selx2, int flags) {
        final int[] state = mState[i];
        if (state[0] != cursorX || state[1] != selx1 || state[2] != selx2 || state[3] != flags) return false;
        final int length = line.getSpaceUsed();
        if (length != mTextLength[i]) return false;
        final char[] saved = mText[i];
        final char[] text = line.mText;
        for (int c = 0; c < length; c++) if (saved[c] != text[c]) return false;
        final long[] savedStyle = mStyle[i];
        for (int c = 0; c < columns; c++) if (savedStyle[c] != line.getStyle(c)) return false;
        return true;
    }

    /** Remember what row i was drawn from. Returns false if it must be re-drawn every frame. */
    private boolean saveRow(int i, TerminalRow line, int columns, int cursorX, int selx1, int selx2, int flags) {
        final int length = line.getSpaceUsed();
        if (mText[i] == null || mText[i].length < length) mText[i] = new char[Math.max(length, columns * 2)];
        System.arraycopy(line.mText, 0, mText[i], 0, length);
        mTextLength[i] = length;
        if (mStyle[i] == null || mStyle[i].length != columns) mStyle[i] = new long[columns];
        boolean hasBitmap = false;
        final long[] style = mStyle[i];
        for (int c = 0; c < columns; c++) {
            style[c] = line.getStyle(c);
            if (TextStyle.isTerminalBitmap(style[c])) hasBitmap = true;
        }
        if (mState[i] == null) mState[i] = new int[4];
        final int[] state = mState[i];
        state[0] = cursorX; state[1] = selx1; state[2] = selx2; state[3] = flags;
        return !hasBitmap;
    }
}
