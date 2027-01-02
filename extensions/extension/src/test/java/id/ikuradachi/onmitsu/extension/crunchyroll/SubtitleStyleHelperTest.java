package id.ikuradachi.onmitsu.extension.crunchyroll;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SubtitleStyleHelperTest {

    @Test
    public void skipsStylesUsedOnlyByPositionedSigns() {
        String script = ""
                + "[Script Info]\n"
                + "PlayResY: 720\n"
                + "[V4+ Styles]\n"
                + "Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, Outline, Shadow, Alignment, MarginV\n"
                + "Style: Default,Arial,40,&H00FFFFFF,&H00000000,2,1,2,20\n"
                + "Style: Sign,Arial,40,&H00ABCDEF,&H00112233,0,0,5,0\n"
                + "[Events]\n"
                + "Format: Layer, Start, End, Style, MarginV, Text\n"
                + "Dialogue: 0,0:00:01.00,0:00:03.00,Default,0,Hello\n"
                + "Dialogue: 0,0:00:01.00,0:00:03.00,Sign,0,{\\pos(320,100)}OPEN\n"
                + "Dialogue: 0,0:00:02.00,0:00:04.00,*Sign,0,{\\move(10,10,20,20)}CLOSED\n";

        String out = SubtitleStyleHelper.rewriteAssScript(
                script, 0.85f, true, 10, 1.5f, 0.5f, "&H0000FFFF", "&H00000000");

        assertTrue(out.contains("Style: Sign,Arial,40,&H00ABCDEF,&H00112233,0,0,5,0\n"));
        assertTrue(out.contains("Style: Default,Arial,34,&H0000FFFF,&H00000000,1.5,0.5,2,30\n"));
    }

    @Test
    public void keepsOverridesOnSharedStyleWhileSkippingInlineFsOnPositionedLine() {
        String script = ""
                + "[Script Info]\n"
                + "PlayResY: 720\n"
                + "[V4+ Styles]\n"
                + "Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, Outline, Shadow, Alignment, MarginV\n"
                + "Style: Default,Arial,40,&H00FFFFFF,&H00000000,2,1,2,20\n"
                + "[Events]\n"
                + "Format: Layer, Start, End, Style, MarginV, Text\n"
                + "Dialogue: 0,0:00:01.00,0:00:03.00,Default,0,{\\fs40}Normal\n"
                + "Dialogue: 0,0:00:01.00,0:00:03.00,Default,0,{\\pos(320,100)\\fs40}Sign\n";

        String out = SubtitleStyleHelper.rewriteAssScript(
                script, 0.85f, true, 0, -1f, -1f, "", "");

        assertTrue(out.contains("Style: Default,Arial,34,&H00FFFFFF,&H00000000,2,1,2,20\n"));
        assertTrue(out.contains("{\\fs34}Normal\n"));
        assertTrue(out.contains("{\\pos(320,100)\\fs40}Sign\n"));
    }

    @Test
    public void leavesRelativeSignedInlineFsTagsUnchanged() {
        String script = ""
                + "[Script Info]\n"
                + "PlayResY: 720\n"
                + "[V4+ Styles]\n"
                + "Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, Outline, Shadow, Alignment, MarginV\n"
                + "Style: Default,Arial,40,&H00FFFFFF,&H00000000,2,1,2,20\n"
                + "[Events]\n"
                + "Format: Layer, Start, End, Style, MarginV, Text\n"
                + "Dialogue: 0,0:00:01.00,0:00:03.00,Default,0,{\\fs+10}Big {\\fs-5}Small {\\fs40}Abs\n";

        String out = SubtitleStyleHelper.rewriteAssScript(
                script, 0.85f, true, 0, -1f, -1f, "", "");

        assertTrue(out.contains("{\\fs+10}Big {\\fs-5}Small {\\fs34}Abs\n"));
    }
}
