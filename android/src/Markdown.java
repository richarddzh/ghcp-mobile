package dev.mobile.relay;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.*;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

final class Markdown {
    private static final Parser PARSER = Parser.builder().build();
    private final SpannableStringBuilder out = new SpannableStringBuilder();

    static CharSequence render(String source) {
        Markdown md = new Markdown();
        md.append(PARSER.parse(source), 0);
        while (md.out.length() > 0 && md.out.charAt(md.out.length() - 1) == '\n')
            md.out.delete(md.out.length() - 1, md.out.length());
        return md.out;
    }

    private void style(int start, Object span) {
        if (start < out.length()) out.setSpan(span, start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void append(Node node, int depth) {
        if (depth > 100) { out.append("…"); return; }
        int start = out.length();
        if (node instanceof Text) out.append(((Text)node).getLiteral());
        else if (node instanceof Code) out.append(((Code)node).getLiteral());
        else if (node instanceof FencedCodeBlock) out.append(((FencedCodeBlock)node).getLiteral());
        else if (node instanceof IndentedCodeBlock) out.append(((IndentedCodeBlock)node).getLiteral());
        else if (node instanceof HtmlBlock) out.append(((HtmlBlock)node).getLiteral());
        else if (node instanceof HtmlInline) out.append(((HtmlInline)node).getLiteral());
        else if (node instanceof SoftLineBreak || node instanceof HardLineBreak) out.append('\n');
        else if (node instanceof ThematicBreak) out.append("────────────");
        else {
            int number = node instanceof OrderedList ? ((OrderedList)node).getStartNumber() : 0;
            for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
                if (child instanceof ListItem) out.append(node instanceof OrderedList ? number++ + ". " : "• ");
                append(child, depth + 1);
            }
        }
        if (node instanceof Code || node instanceof FencedCodeBlock || node instanceof IndentedCodeBlock) {
            style(start, new TypefaceSpan("monospace"));
            style(start, new BackgroundColorSpan(0xffe6edf5));
        } else if (node instanceof Heading) {
            style(start, new StyleSpan(Typeface.BOLD));
            style(start, new RelativeSizeSpan(Math.max(1.05f, 1.5f - .1f * ((Heading)node).getLevel())));
        } else if (node instanceof StrongEmphasis) style(start, new StyleSpan(Typeface.BOLD));
        else if (node instanceof Emphasis) style(start, new StyleSpan(Typeface.ITALIC));
        else if (node instanceof BlockQuote) style(start, new QuoteSpan(0xff5983bb));
        else if (node instanceof Link) {
            style(start, new ForegroundColorSpan(0xff1857bc));
            style(start, new UnderlineSpan());
            out.append(" (").append(((Link)node).getDestination()).append(")");
        }
        if (node instanceof Block && !(node instanceof Document)) {
            if (out.length() > start && out.charAt(out.length() - 1) != '\n') out.append('\n');
            if (node.getNext() != null && !(node instanceof ListItem)) out.append('\n');
        }
    }
}
