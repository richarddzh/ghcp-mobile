package dev.mobile.relay;

import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class SessionTree {
    static final String CHAT = "adhoc:chat";

    private static String groupId(JSONObject item) {
        String project = item.isNull("project") ? "" : item.optString("project");
        return project.isEmpty() ? CHAT : project;
    }

    static final class Outgoing {
        final String prompt;
        final Set<String> known = new HashSet<>();
        String status = "发送中…";

        Outgoing(String prompt, List<JSONObject> messages) {
            this.prompt = prompt;
            for (int i = messages.size() - 1; i >= Math.max(0, messages.size() - 12); i--)
                known.add(messages.get(i).optString("id"));
        }

        static void reconcile(List<Outgoing> pending, JSONArray page) {
            for (int i = 0; i < page.length() && !pending.isEmpty(); i++) {
                JSONObject message = page.optJSONObject(i);
                if (!"user".equals(message.optString("role"))) continue;
                String id = message.optString("id");
                boolean matched = false;
                for (Iterator<Outgoing> it = pending.iterator(); it.hasNext();) {
                    Outgoing item = it.next();
                    if (item.known.add(id) && !matched && item.prompt.equals(message.optString("text"))) {
                        it.remove();
                        matched = true;
                    }
                }
            }
        }
    }

    static int overlap(List<JSONObject> loaded, JSONArray latest, boolean hasMore) {
        if (hasMore && latest.length() > 0) {
            String first = latest.optJSONObject(0).optString("id");
            for (int i = loaded.size() - 1; i >= 0; i--)
                if (loaded.get(i).optString("id").equals(first)) return i;
        }
        return 0;
    }

    static boolean unchanged(List<JSONObject> loaded, JSONArray latest, int start) {
        if (loaded.size() != start + latest.length()) return false;
        for (int i = 0; i < latest.length(); i++)
            if (!loaded.get(start + i).optString("ref").equals(latest.optJSONObject(i).optString("ref"))) return false;
        return true;
    }

    static final class Row {
        final JSONObject item;
        final List<Row> children = new ArrayList<>();
        Row(JSONObject item) { this.item = item; }
    }

    static final class Group {
        final String name;
        final List<Row> roots = new ArrayList<>();
        int count;
        Group(String name) { this.name = name; }
    }

    static Map<String,Group> build(JSONArray sessions) {
        Map<String,Group> groups = new LinkedHashMap<>();
        groups.put(CHAT, new Group("Chat"));
        Map<String,Row> rows = new LinkedHashMap<>();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject item = sessions.optJSONObject(i);
            rows.put(item.optString("id"), new Row(item));
        }
        for (Row row : rows.values()) {
            String key = groupId(row.item);
            Group group = groups.computeIfAbsent(key, ignored -> new Group(row.item.optString("group", key)));
            group.count++;
            Row parent = rows.get(row.item.optString("parent"));
            if (parent != null && key.equals(groupId(parent.item))
                    && !cyclic(row, rows)) parent.children.add(row);
            else group.roots.add(row);
        }
        return groups;
    }

    private static boolean cyclic(Row row, Map<String,Row> rows) {
        Set<Row> seen = new HashSet<>();
        while (row != null) {
            if (!seen.add(row)) return true;
            row = rows.get(row.item.optString("parent"));
        }
        return false;
    }
}
