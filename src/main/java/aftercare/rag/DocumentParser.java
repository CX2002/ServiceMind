package aftercare.rag;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

@Component
class DocumentParser {
    private static final int MAX_TEXT = 1_000_000;
    private static final Set<String> FORMATS =
            Set.of("pdf", "txt", "md", "csv", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "html", "htm");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.+?)\\s*#*\\s*$");

    record Section(String title, Integer page, String text) {
        Section {
            if (title.codePointCount(0, title.length()) > 500) {
                title = title.substring(0, title.offsetByCodePoints(0, 500));
            }
        }
    }

    List<Section> parse(String filename, byte[] bytes) throws IOException {
        int dot = filename.lastIndexOf('.');
        String extension = dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!FORMATS.contains(extension)) {
            throw new IllegalArgumentException("不支持的文档格式");
        }
        List<Section> sections = switch (extension) {
            case "pdf" -> pdf(bytes);
            case "md", "txt", "csv" -> text(filename, bytes, extension);
            default -> tika(filename, bytes);
        };
        var readable = sections.stream().filter(section -> !section.text().isBlank()).toList();
        if (readable.isEmpty()) {
            throw new IllegalArgumentException("文档没有可提取的文字，扫描件请先进行 OCR");
        }
        return readable;
    }

    private List<Section> pdf(byte[] bytes) throws IOException {
        try (var document = Loader.loadPDF(bytes)) {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            var sections = new ArrayList<Section>();
            long total = 0;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(document).strip();
                total += text.length();
                if (total > MAX_TEXT) {
                    throw new IllegalArgumentException("解析后的文档过长，请拆分后导入");
                }
                sections.add(new Section("第 " + page + " 页", page, text));
            }
            return sections;
        }
    }

    private List<Section> text(String filename, byte[] bytes, String extension) throws IOException {
        String content = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        if (content.startsWith("\ufeff")) {
            content = content.substring(1);
        }
        if (content.length() > MAX_TEXT) {
            throw new IllegalArgumentException("解析后的文档过长，请拆分后导入");
        }
        if (!extension.equals("md")) {
            return List.of(new Section(filename, null, content.strip()));
        }

        var sections = new ArrayList<Section>();
        var hierarchy = new String[6];
        String title = filename;
        var body = new StringBuilder();
        String fence = "";
        for (String line : content.split("\\R", -1)) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                String marker = trimmed.substring(0, 3);
                if (fence.isEmpty() || fence.equals(marker)) {
                    fence = fence.isEmpty() ? marker : "";
                }
                body.append(line).append('\n');
                continue;
            }
            var heading = HEADING.matcher(line);
            if (fence.isEmpty() && heading.matches()) {
                sections.add(new Section(title, null, body.toString().strip()));
                body.setLength(0);
                int level = heading.group(1).length();
                java.util.Arrays.fill(hierarchy, level, hierarchy.length, null);
                hierarchy[level - 1] = heading.group(2);
                title = String.join(" / ", java.util.Arrays.stream(hierarchy).filter(java.util.Objects::nonNull).toList());
            } else {
                body.append(line).append('\n');
            }
        }
        sections.add(new Section(title, null, body.toString().strip()));
        return sections;
    }

    private List<Section> tika(String filename, byte[] bytes) throws IOException {
        var metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
        var handler = new OfficeTextHandler(filename);
        try (var stream = new ByteArrayInputStream(bytes)) {
            new AutoDetectParser().parse(stream, new BodyContentHandler(handler), metadata, new ParseContext());
            handler.finishSection();
            return handler.sections;
        } catch (org.apache.tika.exception.TikaException | SAXException ex) {
            throw new IOException("无法解析文档或解析后的文档过长", ex);
        }
    }

    private static final class OfficeTextHandler extends DefaultHandler {
        private final List<Section> sections = new ArrayList<>();
        private final StringBuilder text = new StringBuilder();
        private String title;
        private String heading;
        private int length;
        private int cells;

        private OfficeTextHandler(String title) {
            this.title = title;
        }

        @Override
        public void startElement(String uri, String name, String qualifiedName, org.xml.sax.Attributes attributes)
                throws SAXException {
            if (name.matches("h[1-6]")) {
                finishSection();
                heading = name;
            } else if (name.equals("tr")) {
                append("\n");
                cells = 0;
            } else if ((name.equals("td") || name.equals("th")) && cells++ > 0) {
                append(" | ");
            } else if (name.equals("br")) {
                append("\n");
            }
        }

        @Override
        public void endElement(String uri, String name, String qualifiedName) throws SAXException {
            if (name.equals(heading)) {
                String candidate = text.toString().strip();
                if (!candidate.isEmpty()) {
                    title = candidate;
                }
                text.setLength(0);
                heading = null;
            } else if (Set.of("p", "li", "div", "tr").contains(name)) {
                append("\n");
            }
        }

        @Override
        public void characters(char[] chars, int start, int count) throws SAXException {
            append(new String(chars, start, count));
        }

        private void append(String value) throws SAXException {
            length += value.length();
            if (length > MAX_TEXT) {
                throw new SAXException("文档文本超出限制");
            }
            text.append(value);
        }

        private void finishSection() {
            sections.add(new Section(title, null, text.toString().strip()));
            text.setLength(0);
        }
    }
}
