/*
 * JVM check of HtmlNote.GetSubjectAsTitle(): which title comes out of a Subject header, whatever
 * the sending client did to it.  Run with scripts/title_matrix/run.sh; it needs a debug build
 * (./gradlew assembleDebug) because it loads the app's own compiled classes.
 *
 * The cases below are what the F-Droid review of 2026-12-25 was about, plus what mail clients
 * really put on the wire: raw 8-bit bytes in the header (UTF-8, ISO-8859-1, windows-1252) and
 * RFC 2047 encoded words, including the several-words-in-a-row shape that JavaMail decodes only
 * halfway.
 */

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import javax.mail.Session;
import javax.mail.internet.MimeMessage;

public class TitleTest {

    static Session session = Session.getInstance(new Properties());
    static int failed = 0;

    /**
     * The title of a message built from raw header bytes, as a foreign client would send them.
     * JavaMail reads header lines as ISO-8859-1, which is the misreading the app has to undo.
     */
    static String title(String charset, String subjectBody) throws Exception {
        String raw = "From: =?ISO-8859-1?Q?M=FCller?=@example.com\r\n"
                + "To: notes@example.com\r\n"
                + "Subject: " + subjectBody + "\r\n"
                + "MIME-Version: 1.0\r\n"
                + "Content-Type: text/html; charset=\"" + charset + "\"\r\n"
                + "X-Uniform-Type-Identifier: com.apple.mail-note\r\n"
                + "\r\n"
                + "<html><body>note body</body></html>\r\n";
        MimeMessage m = new MimeMessage(session, new ByteArrayInputStream(raw.getBytes("ISO-8859-1")));
        return nl.enimatek.imapnotesx.Miscs.HtmlNote.GetSubjectAsTitle(m);
    }

    static void check(String name, String actual, String expected) {
        boolean ok = expected.equals(actual);
        if (!ok) failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + " -> \"" + actual + "\""
                + (ok ? "" : "   expected \"" + expected + "\""));
    }

    public static void main(String[] args) throws Exception {
        // A client that puts raw UTF-8 bytes in the header: must not stay "PrÃ¼fbericht"
        String utf8Raw = new String("Prüfbericht".getBytes(StandardCharsets.UTF_8), "ISO-8859-1");
        check("raw 8-bit UTF-8", title("utf-8", utf8Raw), "Prüfbericht");

        // A client that puts raw ISO-8859-1 bytes in the header: the reading is already right
        check("raw 8-bit ISO-8859-1", title("iso-8859-1", "Garfield überlistet den Hund"),
                "Garfield überlistet den Hund");

        // windows-1252 has bytes ISO-8859-1 cannot represent: undefined territory, may not explode
        String cp1252 = new String(new byte[]{0x42, 0x6F, 0x62, (byte) 0x92, 0x6E}, "ISO-8859-1");
        check("raw windows-1252 0x92 unchanged", title("utf-8", cp1252), cp1252);

        // The shapes JavaMail decodes correctly on its own
        check("=?UTF-8?B? Cyrillic", title("utf-8", "=?UTF-8?B?0J/RgNC40LzQtdGA?="), "Пример");
        check("=?ISO-8859-1?Q?", title("iso-8859-1", "=?ISO-8859-1?Q?Pr=FCfbericht?="), "Prüfbericht");
        check("mixed plain + encoded",
                title("utf-8", "Re: =?utf-8?B?RGllIE5vdGl6?= update"), "Re: Die Notiz update");
        check("plain ascii", title("utf-8", "Hello world"), "Hello world");
        check("ascii + iso body", title("iso-8859-1", "Meeting notes"), "Meeting notes");
        check("punctuation kept", title("utf-8", "=?UTF-8?Q?Be_careful=2C_It_works!?="),
                "Be careful, It works!");

        // The shapes JavaMail leaves half finished: several encoded words in a row, which is how
        // clients fold a long subject.  All of them belong to the title.
        check("two encoded words, glued",
                title("utf-8", "=?utf-8?q?Pr=C3=BCfung?==?utf-8?q?_mit_Anhang?="), "Prüfung mit Anhang");
        check("two encoded words, spaced",
                title("utf-8", "=?utf-8?q?Pr=C3=BCfung?= =?utf-8?q?_mit_Anhang?="), "Prüfung mit Anhang");
        check("three encoded words, three charsets",
                title("utf-8", "=?utf-8?B?RGllIE5vdGl6?==?iso-8859-1?Q?s_1?==?windows-1252?B?IzI=?="),
                "Die Notizs 1#2");
        check("glued and spaced words mixed",
                title("utf-8", "=?utf-8?B?RGllIE5vdGl6?==?iso-8859-1?Q?_m=FCht?= =?utf-8?q?_Akkorde?="),
                "Die Notiz müht Akkorde");
        check("question mark right behind a word",
                title("utf-8", "=?UTF-8?B?0J/RgNC40LzQtdGA?=?"), "Пример?");

        // Something that only looks like an encoded word stays the readable text it is
        check("broken base64 word kept", title("utf-8", "=?utf-8?B?!!!not base64?="),
                "=?utf-8?B?!!!not base64?=");

        System.out.println(failed == 0 ? "ALL PASS" : failed + " FAILED");
        if (failed != 0) System.exit(1);
    }
}
