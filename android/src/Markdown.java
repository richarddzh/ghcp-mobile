package dev.mobile.relay;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.*;
import android.view.View;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.commonmark.ext.gfm.tables.*;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

final class Markdown {
    static final Parser PARSER = Parser.builder().extensions(Collections.singletonList(TablesExtension.create())).build();
    final SpannableStringBuilder out = new SpannableStringBuilder();
    final List<Table> tables = new ArrayList<>();
    int weight;

    static final class Cell {
        final CharSequence text;
        final TableCell.Alignment alignment;
        Cell(CharSequence text, TableCell.Alignment alignment) {
            this.text = text;
            this.alignment = alignment;
        }
    }

    static final class Table {
        final int position;
        final List<List<Cell>> rows = new ArrayList<>();

        Table(Node block, int position, Function<Node,CharSequence> format) {
            this.position = position;
            for (Node section = block.getFirstChild(); section != null; section = section.getNext()) {
                for (Node row = section.getFirstChild(); row != null; row = row.getNext()) {
                    List<Cell> cells = new ArrayList<>();
                    for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext())
                        cells.add(new Cell(format.apply(cell), ((TableCell) cell).getAlignment()));
                    rows.add(cells);
                }
            }
        }
    }

    private static final Pattern URL = Pattern.compile("(?i)\\bhttps?://[^\\s<>\"。！？、，；：）】]+");
    private Consumer<String> preview;
    private Consumer<String> browser;
    private String message;
    private boolean insideLink;

    static final class Picture {
        final String message, link;
        Picture(String message, String link) { this.message = message; this.link = link; }
    }

    static boolean web(String link) {
        try {
            java.net.URI uri = new java.net.URI(link);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null;
        } catch (java.net.URISyntaxException e) { return false; }
    }

    private void clickable(int start, String link, Consumer<String> action) {
        style(start, new ClickableSpan() {
            @Override public void onClick(View view) { action.accept(link); }
        });
    }

    private void plain(String text) {
        Matcher matcher = URL.matcher(text);
        int offset = 0;
        while (matcher.find()) {
            int end = matcher.end(), balance = 0;
            for (int i = matcher.start(); i < end; i++) {
                if (text.charAt(i) == '(') balance++;
                if (text.charAt(i) == ')' && --balance < 0) { end = i; break; }
            }
            while (end > matcher.start() && ".,;:!?]'”".indexOf(text.charAt(end - 1)) >= 0) end--;
            String link = text.substring(matcher.start(), end);
            if (!web(link)) continue;
            out.append(text, offset, matcher.start());
            int start = out.length();
            out.append(link);
            clickable(start, link, browser);
            offset = matcher.start() + link.length();
        }
        out.append(text, offset, text.length());
    }

    static Markdown render(String source, String message, Consumer<String> preview, Consumer<String> browser) {
        Markdown md = new Markdown();
        md.message = message;
        md.preview = preview;
        md.browser = browser;
        md.append(PARSER.parse(source), 0);
        while (md.out.length() > 0 && md.out.charAt(md.out.length() - 1) == '\n')
            md.out.delete(md.out.length() - 1, md.out.length());
        md.weight = 1 + source.length();
        return md;
    }

    private void style(int start, Object span) {
        if (start < out.length()) out.setSpan(span, start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void append(Node node, int depth) {
        if (depth > 100) { out.append("…"); return; }
        int start = out.length();
        if (node instanceof TableBlock) {
            tables.add(new Table(node, start, cell -> {
                Markdown inline = new Markdown();
                inline.message = message;
                inline.preview = preview;
                inline.browser = browser;
                inline.append(cell, depth + 1);
                return inline.out;
            }));
            out.append('\ufffc');
        } else if (node instanceof Text) {
            if (insideLink) out.append(((Text)node).getLiteral());
            else plain(((Text)node).getLiteral());
        }
        else if (node instanceof Code) out.append(((Code)node).getLiteral());
        else if (node instanceof FencedCodeBlock) out.append(((FencedCodeBlock)node).getLiteral());
        else if (node instanceof IndentedCodeBlock) out.append(((IndentedCodeBlock)node).getLiteral());
        else if (node instanceof HtmlBlock) out.append(((HtmlBlock)node).getLiteral());
        else if (node instanceof HtmlInline) out.append(((HtmlInline)node).getLiteral());
        else if (node instanceof SoftLineBreak || node instanceof HardLineBreak) out.append('\n');
        else if (node instanceof ThematicBreak) out.append("────────────");
        else {
            boolean previous = insideLink;
            if (node instanceof Link || node instanceof Image) insideLink = true;
            int number = node instanceof OrderedList ? ((OrderedList)node).getStartNumber() : 0;
            for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
                if (child instanceof ListItem) out.append(node instanceof OrderedList ? number++ + ". " : "• ");
                append(child, depth + 1);
            }
            insideLink = previous;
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
        else if (node instanceof Link || node instanceof Image) {
            String link = node instanceof Link ? ((Link)node).getDestination() : ((Image)node).getDestination();
            if (out.length() == start) out.append(node instanceof Image ? "查看图片" : link);
            boolean local = preview != null && !link.startsWith("#") && !link.startsWith("//") &&
                    (!link.matches("(?i)^[a-z][a-z0-9+.-]*:.*") || link.matches("(?i)^(file:///|[a-z]:[\\\\/]).*"));
            if (node instanceof Image && local) style(start, new Picture(message, link));
            if (insideLink) return;
            if (web(link)) clickable(start, link, browser);
            else if (local) {
                clickable(start, link, preview);
            } else out.append(" (").append(link).append(")");
        }
        if (node instanceof Block && !(node instanceof Document)) {
            if (out.length() > start && out.charAt(out.length() - 1) != '\n') out.append('\n');
            if (node.getNext() != null && !(node instanceof ListItem)) out.append('\n');
        }
    }
}
