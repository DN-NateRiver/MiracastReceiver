package top.jast.miracastreceiver.legacy43.dlna;

/** 设备描述与三个服务的 SCPD（移植自上游 DlnaXmlBuilder.kt，内容按 UPnP AVTransport:1 / RenderingControl:1 / ConnectionManager:1 标准）。 */
public final class DlnaXml {
    private DlnaXml() {}

    private static final String SCPD_HEAD =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
        "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">\n" +
        "  <specVersion><major>1</major><minor>0</minor></specVersion>\n";
    private static final String SCPD_TAIL = "</scpd>\n";

    public static String deviceDescription(String uuid, String name, String baseUrl) {
        String n = SoapParser.escapeXml(name);
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
          .append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\n")
          .append("  <specVersion><major>1</major><minor>0</minor></specVersion>\n")
          .append("  <URLBase>").append(baseUrl).append("</URLBase>\n")
          .append("  <device>\n")
          .append("    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\n")
          .append("    <friendlyName>").append(n).append("</friendlyName>\n")
          .append("    <manufacturer>MiracastReceiver</manufacturer>\n")
          .append("    <manufacturerURL>https://github.com/DN-NateRiver/MiracastReceiver</manufacturerURL>\n")
          .append("    <modelDescription>Android 4.3 TV DLNA MediaRenderer</modelDescription>\n")
          .append("    <modelName>MiracastReceiver legacy43</modelName>\n")
          .append("    <modelNumber>0.1</modelNumber>\n")
          .append("    <modelURL>https://github.com/DN-NateRiver/MiracastReceiver</modelURL>\n")
          .append("    <serialNumber>").append(uuid).append("</serialNumber>\n")
          .append("    <UDN>uuid:").append(uuid).append("</UDN>\n")
          .append("    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>\n")
          .append("    <serviceList>\n");
        service(sb, "ConnectionManager");
        service(sb, "AVTransport");
        service(sb, "RenderingControl");
        sb.append("    </serviceList>\n")
          .append("  </device>\n")
          .append("</root>\n");
        return sb.toString();
    }

    private static void service(StringBuilder sb, String id) {
        sb.append("      <service>\n")
          .append("        <serviceType>urn:schemas-upnp-org:service:").append(id).append(":1</serviceType>\n")
          .append("        <serviceId>urn:upnp-org:serviceId:").append(id).append("</serviceId>\n")
          .append("        <SCPDURL>/service/").append(id).append(".xml</SCPDURL>\n")
          .append("        <controlURL>/control/").append(id).append("</controlURL>\n")
          .append("        <eventSubURL>/event/").append(id).append("</eventSubURL>\n")
          .append("      </service>\n");
    }

    public static String connectionManagerScpd() {
        return SCPD_HEAD +
            "  <actionList>\n" +
            action("GetProtocolInfo",
                arg("Source", "out", "SourceProtocolInfo"),
                arg("Sink", "out", "SinkProtocolInfo")) +
            action("GetCurrentConnectionIDs",
                arg("ConnectionIDs", "out", "CurrentConnectionIDs")) +
            action("GetCurrentConnectionInfo",
                arg("ConnectionID", "in", "A_ARG_TYPE_ConnectionID"),
                arg("RcsID", "out", "A_ARG_TYPE_RcsID"),
                arg("AVTransportID", "out", "A_ARG_TYPE_AVTransportID"),
                arg("ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo"),
                arg("PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager"),
                arg("PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID"),
                arg("Direction", "out", "A_ARG_TYPE_Direction"),
                arg("Status", "out", "A_ARG_TYPE_ConnectionStatus")) +
            "  </actionList>\n" +
            "  <serviceStateTable>\n" +
            variable("SourceProtocolInfo", "string") +
            variable("SinkProtocolInfo", "string") +
            variable("CurrentConnectionIDs", "string") +
            variable("A_ARG_TYPE_ConnectionID", "i4") +
            variable("A_ARG_TYPE_RcsID", "i4") +
            variable("A_ARG_TYPE_AVTransportID", "i4") +
            variable("A_ARG_TYPE_ProtocolInfo", "string") +
            variable("A_ARG_TYPE_ConnectionManager", "string") +
            variable("A_ARG_TYPE_Direction", "string") +
            variable("A_ARG_TYPE_ConnectionStatus", "string") +
            "  </serviceStateTable>\n" +
            SCPD_TAIL;
    }

    public static String avTransportScpd() {
        return SCPD_HEAD +
            "  <actionList>\n" +
            action("SetAVTransportURI",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("CurrentURI", "in", "AVTransportURI"),
                arg("CurrentURIMetaData", "in", "AVTransportURIMetaData")) +
            action("SetNextAVTransportURI",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("NextURI", "in", "NextAVTransportURI"),
                arg("NextURIMetaData", "in", "NextAVTransportURIMetaData")) +
            action("Play",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Speed", "in", "TransportPlaySpeed")) +
            action("Pause", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
            action("Stop", arg("InstanceID", "in", "A_ARG_TYPE_InstanceID")) +
            action("Seek",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Unit", "in", "A_ARG_TYPE_SeekMode"),
                arg("Target", "in", "A_ARG_TYPE_SeekTarget")) +
            action("GetTransportInfo",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("CurrentTransportState", "out", "TransportState"),
                arg("CurrentTransportStatus", "out", "TransportStatus"),
                arg("CurrentSpeed", "out", "TransportPlaySpeed")) +
            action("GetPositionInfo",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Track", "out", "NumberOfTracks"),
                arg("TrackDuration", "out", "CurrentTrackDuration"),
                arg("TrackMetaData", "out", "CurrentTrackMetaData"),
                arg("TrackURI", "out", "CurrentTrackURI"),
                arg("RelTime", "out", "RelativeTimePosition"),
                arg("AbsTime", "out", "AbsoluteTimePosition"),
                arg("RelCount", "out", "RelativeCounterPosition"),
                arg("AbsCount", "out", "AbsoluteCounterPosition")) +
            action("GetMediaInfo",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("NrTracks", "out", "NumberOfTracks"),
                arg("MediaDuration", "out", "CurrentMediaDuration"),
                arg("CurrentURI", "out", "AVTransportURI"),
                arg("CurrentURIMetaData", "out", "AVTransportURIMetaData"),
                arg("NextURI", "out", "NextAVTransportURI"),
                arg("NextURIMetaData", "out", "NextAVTransportURIMetaData"),
                arg("PlayMedium", "out", "PlaybackStorageMedium"),
                arg("RecordMedium", "out", "RecordStorageMedium"),
                arg("WriteStatus", "out", "RecordMediumWriteStatus")) +
            action("GetCurrentTransportActions",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Actions", "out", "CurrentTransportActions")) +
            action("GetTransportSettings",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("PlayMode", "out", "TransportPlayMode"),
                arg("RecQualityMode", "out", "TransportRecordQualityMode")) +
            "  </actionList>\n" +
            "  <serviceStateTable>\n" +
            variable("TransportState", "string") +
            variable("TransportStatus", "string") +
            variable("TransportPlaySpeed", "string") +
            variable("AVTransportURI", "string") +
            variable("AVTransportURIMetaData", "string") +
            variable("NextAVTransportURI", "string") +
            variable("NextAVTransportURIMetaData", "string") +
            variable("CurrentTrackURI", "string") +
            variable("CurrentTrackMetaData", "string") +
            variable("NumberOfTracks", "ui4") +
            variable("CurrentTrack", "ui4") +
            variable("CurrentTrackDuration", "string") +
            variable("CurrentMediaDuration", "string") +
            variable("CurrentTransportActions", "string") +
            variable("TransportPlayMode", "string") +
            variable("TransportRecordQualityMode", "string") +
            variable("RelativeTimePosition", "string") +
            variable("AbsoluteTimePosition", "string") +
            variable("RelativeCounterPosition", "i4") +
            variable("AbsoluteCounterPosition", "i4") +
            variable("PlaybackStorageMedium", "string") +
            variable("RecordStorageMedium", "string") +
            variable("RecordMediumWriteStatus", "string") +
            variable("A_ARG_TYPE_InstanceID", "ui4") +
            variable("A_ARG_TYPE_SeekMode", "string") +
            variable("A_ARG_TYPE_SeekTarget", "string") +
            "  </serviceStateTable>\n" +
            SCPD_TAIL;
    }

    public static String renderingControlScpd() {
        return SCPD_HEAD +
            "  <actionList>\n" +
            action("GetVolume",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Channel", "in", "A_ARG_TYPE_Channel"),
                arg("CurrentVolume", "out", "Volume")) +
            action("SetVolume",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Channel", "in", "A_ARG_TYPE_Channel"),
                arg("DesiredVolume", "in", "Volume")) +
            action("GetMute",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Channel", "in", "A_ARG_TYPE_Channel"),
                arg("CurrentMute", "out", "Mute")) +
            action("SetMute",
                arg("InstanceID", "in", "A_ARG_TYPE_InstanceID"),
                arg("Channel", "in", "A_ARG_TYPE_Channel"),
                arg("DesiredMute", "in", "Mute")) +
            "  </actionList>\n" +
            "  <serviceStateTable>\n" +
            variable("Volume", "ui2") +
            variable("Mute", "boolean") +
            variable("A_ARG_TYPE_InstanceID", "ui4") +
            variable("A_ARG_TYPE_Channel", "string") +
            "  </serviceStateTable>\n" +
            SCPD_TAIL;
    }

    private static String action(String name, String... args) {
        StringBuilder sb = new StringBuilder();
        sb.append("    <action>\n      <name>").append(name).append("</name>\n      <argumentList>\n");
        for (String a : args) {
            String[] p = a.split("\\|");
            sb.append("        <argument><name>").append(p[0]).append("</name><direction>").append(p[1])
              .append("</direction><relatedStateVariable>").append(p[2]).append("</relatedStateVariable></argument>\n");
        }
        sb.append("      </argumentList>\n    </action>\n");
        return sb.toString();
    }

    private static String arg(String name, String dir, String var) {
        return name + "|" + dir + "|" + var;
    }

    private static String variable(String name, String type) {
        boolean sendEvents = "Volume".equals(name) || "Mute".equals(name)
            || "TransportState".equals(name) || "TransportStatus".equals(name)
            || "AVTransportURI".equals(name) || "AVTransportURIMetaData".equals(name)
            || "CurrentTrackURI".equals(name) || "CurrentTrackMetaData".equals(name)
            || "NumberOfTracks".equals(name) || "CurrentTrack".equals(name)
            || "CurrentTrackDuration".equals(name) || "CurrentTransportActions".equals(name);
        return "    <stateVariable sendEvents=\"" + (sendEvents ? "yes" : "no") + "\"><name>" + name
            + "</name><dataType>" + type + "</dataType></stateVariable>\n";
    }
}
