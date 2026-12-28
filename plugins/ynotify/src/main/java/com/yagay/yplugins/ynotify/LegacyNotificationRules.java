package com.yagay.yplugins.ynotify;

import com.yagay.common.sdk.plugin.YPluginProtocol;
import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashSet;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

final class LegacyNotificationRules {
    static final int MAX_XML = 128 * 1024;

    static NotificationAppRules parse(String xml) throws IOException, XmlPullParserException {
        if (xml.length() > MAX_XML || xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY"))
            throw new IOException("Unsupported legacy rules XML");
        var parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setInput(new StringReader(xml));
        if (parser.nextTag() != XmlPullParser.START_TAG || !"map".equals(parser.getName()))
            throw new IOException("Expected a preference map");
        var ignored = new LinkedHashSet<String>();
        var redacted = new LinkedHashSet<String>();
        boolean found = false;
        int event;
        while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
            if (parser.getDepth() > 8) throw new IOException("Nested preference limit");
            if (event != XmlPullParser.START_TAG || parser.getDepth() != 2 || !"set".equals(parser.getName()))
                continue;
            String name = parser.getAttributeValue(null,"name");
            var target = "ignored_packages".equals(name) ? ignored : "redacted_packages".equals(name) ? redacted : null;
            if (target == null) continue;
            found = true;
            while ((event = parser.nextTag()) == XmlPullParser.START_TAG) {
                if (!"string".equals(parser.getName())) throw new IOException("Invalid package entry");
                String pkg = parser.nextText().trim();
                if (!YPluginProtocol.validPackage(pkg)) throw new IOException("Invalid package name");
                target.add(pkg);
                if (target.size() > 512) throw new IOException("Package rule limit");
            }
            if (event != XmlPullParser.END_TAG || !"set".equals(parser.getName()))
                throw new IOException("Invalid rule set");
        }
        if (!found) throw new IOException("No notification capture rules found");
        return new NotificationAppRules(ignored,redacted);
    }
}
