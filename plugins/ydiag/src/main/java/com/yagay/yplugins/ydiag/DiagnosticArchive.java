package com.yagay.yplugins.ydiag;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** AI-readable diagnostic archive ported from the YSuite YDiag exporter (summary/issues/timeline/evidence). */
final class DiagnosticArchive {
    private DiagnosticArchive() {}

    static byte[] build(long startedAt, long endedAt, List<String> targets, List<Long> marks, boolean root,
                        List<IssueDetector.Issue> issues, List<String> timeline, List<String> logLines,
                        String processSnapshot, String hostReport, String issueSummary) throws IOException, JSONException {
        return build(startedAt, endedAt, targets, marks, root, issues, timeline, logLines, processSnapshot,
            hostReport, issueSummary, Map.of());
    }

    static byte[] build(long startedAt, long endedAt, List<String> targets, List<Long> marks, boolean root,
                        List<IssueDetector.Issue> issues, List<String> timeline, List<String> logLines,
                        String processSnapshot, String hostReport, String issueSummary,
                        Map<String, String> evidence) throws IOException, JSONException {
        return build(startedAt, endedAt, targets, marks, root, issues, timeline, logLines, processSnapshot,
            hostReport, issueSummary, evidence, List.of());
    }

    static byte[] build(long startedAt, long endedAt, List<String> targets, List<Long> marks, boolean root,
                        List<IssueDetector.Issue> issues, List<String> timeline, List<String> logLines,
                        String processSnapshot, String hostReport, String issueSummary,
                        Map<String, String> evidence, List<String> enabledOptions) throws IOException, JSONException {
        JSONObject summary = new JSONObject();
        summary.put("formatVersion", 2);
        summary.put("app", "YDiag");
        summary.put("targetPackages", new JSONArray(targets));
        summary.put("sessionStart", startedAt);
        summary.put("sessionEnd", endedAt);
        summary.put("problemMarks", new JSONArray(marks));
        summary.put("rootAvailable", root);
        summary.put("logLines", logLines.size());
        summary.put("issueCount", issues.size());
        int errors = 0, warnings = 0;
        for (IssueDetector.Issue issue : issues) {
            if ("FATAL".equals(issue.severity()) || "ERROR".equals(issue.severity())) errors++;
            else if ("WARNING".equals(issue.severity())) warnings++;
        }
        summary.put("fatalOrErrorCount", errors);
        summary.put("warningCount", warnings);
        JSONArray evidenceNames = new JSONArray();
        for (String name : evidence.keySet()) evidenceNames.put(name);
        summary.put("evidence", evidenceNames);
        summary.put("enabledOptions", new JSONArray(enabledOptions));

        JSONArray issueJson = new JSONArray();
        StringBuilder diagnosis = new StringBuilder();
        diagnosis.append("YDiag diagnosis\n================\n");
        diagnosis.append("Targets: ").append(String.join(", ", targets)).append('\n');
        diagnosis.append("Problem marks: ").append(marks).append('\n');
        diagnosis.append("Issues: ").append(issues.size()).append(" (fatal/error ").append(errors)
                .append(", warning ").append(warnings).append(")\n");
        diagnosis.append("Categories: ").append(issueSummary).append('\n');
        if (!evidence.isEmpty()) {
            diagnosis.append("Evidence files: ");
            boolean first = true;
            for (String name : evidence.keySet()) {
                if (!first) diagnosis.append(", ");
                diagnosis.append("evidence/").append(name).append(".txt");
                first = false;
            }
            diagnosis.append('\n');
        }
        for (IssueDetector.Issue issue : issues) {
            JSONObject item = new JSONObject();
            item.put("timestamp", issue.timestamp());
            item.put("severity", issue.severity());
            item.put("category", issue.category());
            item.put("title", issue.title());
            item.put("detail", issue.detail());
            issueJson.put(item);
            if (issueJson.length() <= 50) {
                diagnosis.append('[').append(issue.severity()).append("] ")
                        .append(issue.category()).append(": ").append(issue.title()).append('\n');
            }
        }
        String readme = "YDiag diagnostic package\n\nRecommended analysis order:\n"
                + "1. summary.json\n2. diagnosis.txt\n3. issues.json\n4. timeline.jsonl\n"
                + "5. process-snapshot.txt\n6. logcat.txt\n7. host-report.txt\n"
                + "8. evidence/*.txt (optional root evidence: exit-info, anr, tombstones, meminfo, selinux, kernel, lsposed)\n\n"
                + "Problem marks are explicit timestamps chosen by the user. Prioritize events around them.\n"
                + "Raw logs are retained for verification; summary files are indexes, not replacements.\n";

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            put(zip, "summary.json", summary.toString(2));
            put(zip, "diagnosis.txt", diagnosis.toString());
            put(zip, "issues.json", issueJson.toString(2));
            put(zip, "timeline.jsonl", String.join("\n", timeline));
            put(zip, "process-snapshot.txt", processSnapshot);
            put(zip, "logcat.txt", String.join("\n", logLines));
            put(zip, "host-report.txt", hostReport);
            for (Map.Entry<String, String> entry : evidence.entrySet()) {
                String name = entry.getKey() == null ? "evidence" : entry.getKey().replaceAll("[^A-Za-z0-9_.-]", "_");
                put(zip, "evidence/" + name + ".txt", entry.getValue() == null ? "" : entry.getValue());
            }
            put(zip, "README-AI.txt", readme);
        }
        return bytes.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
