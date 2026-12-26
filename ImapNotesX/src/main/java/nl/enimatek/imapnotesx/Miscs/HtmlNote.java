/*
 * Copyright (C) 2022-2025 - Peter Korf <peter@niendo.de>
 * and Contributors.
 *
 * This file is part of ImapNotes3.
 *
 * ImapNotes3 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package nl.enimatek.imapnotesx.Miscs;

import android.text.Html;
import android.text.Spannable;
import android.text.SpannableString;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import nl.enimatek.imapnotesx.Data.OneNote;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.activation.CommandMap;
import javax.activation.MailcapCommandMap;
import javax.mail.BodyPart;
import javax.mail.Flags;
import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.Session;
import javax.mail.internet.ContentType;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.mail.internet.MimeUtility;


public class HtmlNote {

    private static final String TAG = "IN_HtmlNote";
    /**
     * Log the decoded and the raw Subject of every note title, see GetSubjectAsTitle.  Off by
     * default because it writes note titles to logcat; switch it on to find out what a server
     * really put into its headers.
     */
    private static final boolean DEBUG_SUBJECT = false;
    private static final Pattern patternBodyBgColor = Pattern.compile("background-color:(.*?);", Pattern.MULTILINE);

    /**
     * One RFC 2047 encoded word, in any spelling: {@code =?UTF-8?B?...?=}, {@code =?utf-8?q?...?=},
     * {@code =?iso-8859-1?Q?...?=}.  The charset part never contains a question mark or a space, and
     * neither does the encoded text: base64 has no question mark and quoted printable writes every
     * byte that is not printable as {@code =XX}.
     */
    private static final Pattern ENCODED_WORD =
            Pattern.compile("=\\?([^?\\s]+)\\?([BbQq])\\?([^?]*)\\?=");

    /**
     * What a base64 payload may hold.  JavaMail's base64 decoder quietly drops everything else, so
     * without this check a header that merely looks like an encoded word would be turned into garbage
     * instead of being left as the readable text it is.
     */
    private static final Pattern BASE64_PAYLOAD = Pattern.compile("(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?");

    public final String text;
    @NonNull
    public final String color;

    public HtmlNote(String text,
                    @NonNull String color) {
        this.text = text;
        this.color = color;
    }

    @NonNull
    public static Message GetMessageFromNote(@NonNull OneNote note, String noteBody) throws MessagingException {
        Properties props = new Properties();
        Session session = Session.getDefaultInstance(props, null);
        MimeMessage message = new MimeMessage(session);

        try {
            message.setFlag(Flags.Flag.SEEN, true);
            message.setHeader("X-Uniform-Type-Identifier", "com.apple.mail-note");
            message.setHeader("X-Mailer", Utilities.FullApplicationName);
            UUID uuid = UUID.randomUUID();
            message.setHeader("X-Universally-Unique-Identifier", uuid.toString());
        } catch (MessagingException e) {
            Log.w(TAG, "GetMessageFromNote setHeader failed:", e);
        }
/*
            <!DOCTYPE html>
            <html>
            <body style="background-color:khaki;"><div>
            </div>
            </body>
            </html>

        noteBody = noteBody.replaceFirst("<p dir=ltr>", "<div>");
        noteBody = noteBody.replaceFirst("<p dir=\"ltr\">", "<div>");
        noteBody = noteBody.replaceAll("<p dir=ltr>", "<div>&nbsp;</div><div>");
        noteBody = noteBody.replaceAll("<p dir=\"ltr\">", "<div>&nbsp;</div><div>");
        noteBody = noteBody.replaceAll("</p>", "</div>");
 */
        if (!noteBody.contains("</div>")) {
            noteBody = noteBody.replaceFirst("<br>", "</div><div>");
        }

        Document doc = Jsoup.parse(noteBody, "utf-8");
        String bodyStyle = doc.select("body").attr("style");
        doc.outputSettings().prettyPrint(false);
        if (!note.GetBgColor().equals("none")) {
            Matcher matcherColor = HtmlNote.patternBodyBgColor.matcher(bodyStyle);
            String BgColorStr = "background-color:" + note.GetBgColor() + ";";
            if (matcherColor.find()) {
                bodyStyle = matcherColor.replaceFirst(BgColorStr);
            } else {
                bodyStyle = BgColorStr + bodyStyle;
            }
            doc.select("body").attr("style", bodyStyle);
        }
        try {
            message.setText(doc.toString(), "utf-8", "html");
        } catch (MessagingException e) {
            Log.e(TAG, "GetMessageFromNote setText fatal failed:", e);
            throw e;
        }
        return (message);
    }

    /**
     * The Subject of a note as the title of the note, decoded whatever the sender did.
     * <p>
     * JavaMail decodes RFC 2047 encoded words and knows the charset they name ({@code UTF-8},
     * {@code iso-8859-1}, {@code windows-1252}, in any spelling), so for such a subject its answer is
     * right and has to be left alone.  The repair below is only for servers and clients (such as
     * posteo.de) that put the raw bytes of a non us-ascii subject into the header; the header parser
     * reads those as ISO-8859-1, and that has to be undone.
     * <p>
     * Doing the repair blindly damages the subjects that were never broken, which is what the F-Droid
     * review of 2026-12-25 reported: a correctly decoded "Жизнь" has no ISO-8859-1 representation
     * at all and came back as "?????", and a Latin-1 subject was re-read as UTF-8 into mojibake.  So
     * the repair is limited to titles that can really be an ISO-8859-1 misreading and whose bytes are
     * valid UTF-8; everything else is kept exactly as JavaMail decoded it.
     *
     * @return the title, or null when the message carries none.
     */
    @Nullable
    public static String GetSubjectAsTitle(@NonNull Message message) {
        String title;
        try {
            title = message.getSubject();
        } catch (MessagingException e) {
            Log.e(TAG, "GetSubjectAsTitle failed", e);
            return null;
        }
        if (title == null) {
            return null;
        }
        String rawValue = GetRawSubjectHeader(message);
        if (DEBUG_SUBJECT) {
            // Worth keeping: which of the three shapes a server really sent is the question this
            // method has to answer, and it cannot be answered from a bug report without it.
            Log.d(TAG, "GetSubjectAsTitle: decoded=<" + title + "> raw=<" + rawValue + ">");
        }
        if (rawValue != null && ENCODED_WORD.matcher(rawValue).find()) {
            // The sender encoded the header, so the raw value is decoded here rather than taken from
            // JavaMail: JavaMail works through a header word by word and stops at a second encoded
            // word that follows the first without whitespace, which is exactly how clients fold a
            // long subject (=?utf-8?q?text1?==?utf-8?q?text2?=).
            String decoded = DecodeEncodedWords(rawValue);
            if (decoded != null) {
                return decoded;
            }
        }
        String completed = DecodeEncodedWords(title);
        if (completed != null) {
            // An encoded word left in what JavaMail handed over, without one visible in the raw
            // value: an IMAP server that put an already decoded title in its ENVELOPE.
            return completed;
        }
        // Bytes that a header parser read as ISO-8859-1 can only ever have become characters of that
        // charset.  A title with anything above U+00FF therefore was decoded from an encoded word -
        // on an IMAP message getHeader() hands back the ENVELOPE value, which is already decoded, so
        // the absence of an encoded word proves nothing.  Converting such a title anyway is what
        // turned "Жизнь" into "?????" in the F-Droid review of 2026-12-25.
        for (int i = 0; i < title.length(); i++) {
            if (title.charAt(i) > 0x00FF) {
                return title;
            }
        }
        byte[] bytes = title.getBytes(StandardCharsets.ISO_8859_1);
        try {
            // Valid UTF-8 without an encoded word: the sender forgot to encode the header, undo the
            // ISO-8859-1 reading of it.
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            // Not UTF-8, so the subject really was Latin-1 and the reading of it is already right.
            Log.d(TAG, "GetSubjectAsTitle: keeping the ISO-8859-1 reading of the subject");
            return title;
        }
    }

    /**
     * The Subject exactly as the server sent it, before any decoding, or null when the message
     * carries none.  Only this shows whether the sender encoded the header: {@code getSubject()}
     * hands back what JavaMail made of it, which is decoded as far as JavaMail got.  The one
     * argument {@code getHeader} is the raw reading of the header, the charset argument (absent in
     * the Android build of JavaMail) is the decoded one.
     */
    @Nullable
    private static String GetRawSubjectHeader(@NonNull Message message) {
        try {
            String[] header = message.getHeader("Subject");
            return (header == null || header.length == 0) ? null : header[0];
        } catch (MessagingException | RuntimeException e) {
            Log.d(TAG, "GetRawSubjectHeader failed", e);
            return null;
        }
    }

    /**
     * Read a subject that contains RFC 2047 encoded words, leaving the text around them alone.
     * <p>
     * This is the decoder JavaMail does not have: it works through a header value part by part and
     * stops at a second encoded word that follows the first without whitespace, so a long subject a
     * client folded into {@code =?utf-8?q?text1?==?utf-8?q?text2?=} comes back from it with half of
     * the subject still encoded.
     *
     * @return the text with its encoded words decoded, or null when it holds none at all.
     */
    @Nullable
    private static String DecodeEncodedWords(@NonNull String subject) {
        Matcher matcher = ENCODED_WORD.matcher(subject);
        if (!matcher.find()) {
            return null;
        }
        StringBuilder decoded = new StringBuilder();
        int copied = 0;
        boolean previousWasWord = false;
        do {
            String gap = subject.substring(copied, matcher.start());
            String word = DecodeEncodedWord(matcher.group(1), matcher.group(2), matcher.group(3));
            // Whitespace between two encoded words is folding, not text (RFC 2047 section 5.3);
            // whitespace around a word that stands in ordinary text is kept.
            if (!(previousWasWord && gap.trim().isEmpty())) {
                decoded.append(gap);
            }
            // An encoded word that cannot be read stays visible instead of swallowing title text.
            decoded.append(word != null ? word : matcher.group());
            previousWasWord = word != null;
            copied = matcher.end();
        } while (matcher.find());
        decoded.append(subject, copied, subject.length());
        return decoded.toString();
    }

    /**
     * The text of one encoded word: the payload un-Base64'ed or un-quoted-printable'ed (streams, so
     * that the bytes stay bytes), then read in the charset the word itself names.  Underscores are
     * how the Q encoding writes a space.
     *
     * @return the text, or null when payload or charset cannot be read.
     */
    @Nullable
    private static String DecodeEncodedWord(@NonNull String charset, @NonNull String encoding,
                                            @NonNull String payload) {
        try {
            boolean base64 = "B".equalsIgnoreCase(encoding);
            if (base64 && !BASE64_PAYLOAD.matcher(payload).matches()) {
                Log.d(TAG, "DecodeEncodedWord: <" + payload + "> is not base64, keeping it");
                return null;
            }
            // JavaMail names its codecs, RFC 2047 names them with a single letter; the Q encoding
            // writes a space as an underscore, which is undone before decoding.
            String codec = base64 ? "base64" : "quoted-printable";
            String data = base64 ? payload : payload.replace('_', ' ');
            InputStream reader = MimeUtility.decode(
                    new ByteArrayInputStream(data.getBytes(StandardCharsets.ISO_8859_1)), codec);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int read = reader.read(buffer); read > 0; read = reader.read(buffer)) {
                bytes.write(buffer, 0, read);
            }
            return new String(bytes.toByteArray(), charsetOf(charset));
        } catch (IOException | MessagingException | RuntimeException e) {
            Log.d(TAG, "DecodeEncodedWord: leaving <" + payload + "> as it is: " + e);
            return null;
        }
    }

    /**
     * The charset an encoded word names, with the RFC 2231 language suffix ({@code UTF-8*EN}) cut
     * off.  A name Java cannot read is taken as UTF-8, the charset today's clients send.
     */
    @NonNull
    private static Charset charsetOf(@NonNull String charset) {
        int suffix = charset.indexOf('*');
        try {
            return Charset.forName(suffix < 0 ? charset : charset.substring(0, suffix));
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }

    @NonNull
    public static HtmlNote GetNoteFromMessage(@NonNull Message message) {
        ContentType contentType;
        String stringres = "";

        MailcapCommandMap mc = (MailcapCommandMap) CommandMap.getDefaultCommandMap();
        mc.addMailcap("text/html;; x-java-content-handler=com.sun.mail.handlers.text_html");
        mc.addMailcap("text/xml;; x-java-content-handler=com.sun.mail.handlers.text_xml");
        mc.addMailcap("text/plain;; x-java-content-handler=com.sun.mail.handlers.text_plain");
        mc.addMailcap("multipart/*;; x-java-content-handler=com.sun.mail.handlers.multipart_mixed");
        mc.addMailcap("message/rfc822;; x-java-content-handler=com.sun.mail.handlers.message_rfc822");
        CommandMap.setDefaultCommandMap(mc);

        try {
            Log.v(TAG, "GetNoteFromMessage :" + message);
            contentType = new ContentType(message.getContentType());

            if (message.isMimeType("multipart/*")) {
                MimeMultipart mimeMultipart = (MimeMultipart) message.getContent();
                stringres = getTextFromMimeMultipart(mimeMultipart);
            } else {
                if (contentType.match("text/html")) {
                    stringres = (String) message.getContent();
                }
                // import plain text notes
                if (contentType.match("text/plain")) {
                    stringres = (String) message.getContent();
                    Spannable text = new SpannableString(stringres);
                    stringres = Html.toHtml(text, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE);
                    stringres = stringres.replaceFirst("<p dir=\"ltr\">", "");
                }
            }

        } catch (Exception e) {
            // FIXME more to do
            Log.e(TAG, "GetNoteFromMessage failed", e);
        }

        return new HtmlNote(
                getText(stringres),
                getColor(stringres));
    }

    // https://stackoverflow.com/questions/11240368/how-to-read-text-inside-body-of-mail-using-javax-mail
    private static String getTextFromMimeMultipart(
            MimeMultipart mimeMultipart) throws IOException, MessagingException {

        int count = mimeMultipart.getCount();
        if (count == 0)
            throw new MessagingException("Multipart with no body parts not supported.");
        boolean multipartAlt = new ContentType(mimeMultipart.getContentType()).match("multipart/alternative");
        if (multipartAlt)
            // alternatives appear in an order of increasing
            // faithfulness to the original content. Customize as req'd.
            return getTextFromBodyPart(mimeMultipart.getBodyPart(count - 1));
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < count; i++) {
            BodyPart bodyPart = mimeMultipart.getBodyPart(i);
            result.append(getTextFromBodyPart(bodyPart));
        }
        return result.toString();
    }

    private static String getTextFromBodyPart(
            BodyPart bodyPart) throws IOException, MessagingException {

        String result = "";
        if (bodyPart.isMimeType("text/plain")) {
            Spannable text = new SpannableString((String) bodyPart.getContent());
            result = Html.toHtml(text, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE);
            result = result.replaceFirst("<p dir=\"ltr\">", "");
        } else if (bodyPart.isMimeType("text/html")) {
            result = (String) bodyPart.getContent();
            //result = org.jsoup.Jsoup.parse(html).text();
        } else if (bodyPart.isMimeType("image/*")) {
            MimeBodyPart mp = (MimeBodyPart) bodyPart;
            //mp.saveFile(ImapNotes3.GetRootDir()+mp.getFileName());
        } else if (bodyPart.getContent() instanceof MimeMultipart) {
            result = getTextFromMimeMultipart((MimeMultipart) bodyPart.getContent());
        }
        return result;
    }

    private static String getText(@NonNull String stringres) {
        return stringres;
    }

    @NonNull
    private static String getColor(@NonNull String stringres) {
        Document doc = Jsoup.parse(stringres, "utf-8");
        String bodyStyle = doc.select("body").attr("style");
        Matcher matcherColor = patternBodyBgColor.matcher(bodyStyle);
        if (matcherColor.find()) {
            String colorName = Objects.requireNonNull(matcherColor.group(1)).toLowerCase(Locale.ROOT);
            return ((colorName.isEmpty()) || colorName.equals("null") || colorName.equals("transparent")) ? "none" : colorName;
        } else {
            return "none";
        }
    }

}
