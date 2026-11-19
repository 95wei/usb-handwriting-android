package local.plotter;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.Arrays;

final class NoteFormat {
    static final String[] ENCODINGS = {"GBK", "UTF-8", "GB18030", "UTF-16"};
    static final NoteFormat DEFAULT = new NoteFormat(false, 1, NoteLayout.FirstLine.LEFT, ENCODINGS[0]);

    final NoteLayout.Paragraphs paragraphs;
    final String encoding;

    NoteFormat(boolean automatic, int indent, NoteLayout.FirstLine firstLine, String encoding) {
        this.paragraphs = new NoteLayout.Paragraphs(automatic, indent, firstLine);
        this.encoding = encoding;
    }

    String encode() {
        return (paragraphs.autoIndent ? "1" : "0") + "," + paragraphs.indent + "," +
                paragraphs.firstLine.name() + "," + encoding;
    }

    static NoteFormat decode(String value) {
        String[] fields = value.split(",", -1);
        if (fields.length != 4 || !Arrays.asList(ENCODINGS).contains(fields[3])) return DEFAULT;
        try {
            return new NoteFormat("1".equals(fields[0]), Integer.parseInt(fields[1]),
                    NoteLayout.FirstLine.valueOf(fields[2]), fields[3]);
        } catch (IllegalArgumentException e) {
            return DEFAULT;
        }
    }

    static String readText(InputStream source, String encoding) throws IOException {
        Reader reader = new InputStreamReader(source, Charset.forName(encoding).newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT));
        StringBuilder contents = new StringBuilder();
        char[] buffer = new char[2048];
        try {
            for (int count; (count = reader.read(buffer)) != -1;) {
                contents.append(buffer, 0, count);
                if (contents.length() > NoteLayout.TEXT_LIMIT + 1)
                    throw new IOException("导入文本超过 12000 个字符");
            }
        } catch (CharacterCodingException e) {
            throw new IOException("文本编码不符，请切换文件编码后再导入", e);
        }
        if (contents.length() > 0 && contents.charAt(0) == '\uFEFF') contents.deleteCharAt(0);
        if (contents.length() > NoteLayout.TEXT_LIMIT) throw new IOException("导入文本超过 12000 个字符");
        return contents.toString();
    }
}
