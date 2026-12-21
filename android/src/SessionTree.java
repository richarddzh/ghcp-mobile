package dev.mobile.relay;

import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class SessionTree {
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
        Map<String,Row> rows = new LinkedHashMap<>();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject item = sessions.optJSONObject(i);
            rows.put(item.optString("id"), new Row(item));
        }
        for (Row row : rows.values()) {
            String name = row.item.optString("group", "Chats");
            String key = row.item.optString("project", name);
            Group group = groups.computeIfAbsent(key, ignored -> new Group(name));
            group.count++;
            Row parent = rows.get(row.item.optString("parent"));
            if (parent != null && key.equals(parent.item.optString("project", parent.item.optString("group", "Chats")))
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
