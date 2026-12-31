package top.jast.miracastreceiver.legacy43.dlna;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SOAP / DIDL 解析工具，移植自上游 dlna/DlnaMediaRenderer.kt 的 SoapParser。 */
public final class SoapParser {
    private SoapParser() {}

    /** {@code "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"} → SetAVTransportURI */
    public static String extractAction(String soapAction) {
        if (soapAction == null) return "";
        String s = soapAction.trim().replace("\"", "");
        int hash = s.lastIndexOf('#');
        return hash >= 0 ? s.substring(hash + 1).trim() : s.trim();
    }

    /** 依次尝试：CDATA 形式（含命名空间前缀）、标准标签、带命名空间前缀的标签、兜底模糊匹配。 */
    public static String extractTagValue(String xml, String tagName) {
        if (xml == null || tagName == null) return "";
        int flags = Pattern.DOTALL | Pattern.CASE_INSENSITIVE;
        String quoted = Pattern.quote(tagName);
        // CDATA 形式必须先于普通形式匹配，否则普通形式的 .*? 会把 <![CDATA[...]]> 整个吞进值里
        String[] patterns = new String[] {
            "<" + quoted + "><!\\[CDATA\\[(.*?)\\]\\]></" + quoted + ">",
            "<" + quoted + "[^>]*>\\s*<!\\[CDATA\\[(.*?)\\]\\]>\\s*</" + quoted + ">",
            "<[^:>]+:" + quoted + "><!\\[CDATA\\[(.*?)\\]\\]></[^:>]+:" + quoted + ">",
            "<" + quoted + ">(.*?)</" + quoted + ">",
            "<[^:>]+:" + quoted + ">(.*?)</[^:>]+:" + quoted + ">"
        };
        for (String p : patterns) {
            Matcher m = Pattern.compile(p, flags).matcher(xml);
            if (m.find()) {
                String v = m.group(1) == null ? "" : m.group(1).trim();
                if (v.length() > 0) return v;
            }
        }
        Matcher m = Pattern.compile("<[^>]*" + quoted + "[^>]*>(.*?)</[^>]*>", flags).matcher(xml);
        if (m.find()) {
            return m.group(1) == null ? "" : m.group(1).trim();
        }
        return "";
    }

    public static String escapeXml(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;");
    }

    public static String decodeXmlEntities(String value) {
        if (value == null) return "";
        return value.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'");
    }

    public static String formatTime(long ms) {
        long total = Math.max(0, ms) / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    /** "H:MM:SS"（可带小数秒）→ 毫秒；无法解析返回 0。 */
    public static long parseTimeToMs(String time) {
        if (time == null) return 0L;
        String[] parts = time.trim().split(":");
        if (parts.length != 3) return 0L;
        try {
            long h = Long.parseLong(parts[0].trim());
            long m = Long.parseLong(parts[1].trim());
            double s = Double.parseDouble(parts[2].trim());
            return (long) ((h * 3600 + m * 60 + s) * 1000);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
