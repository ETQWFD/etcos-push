package com.etcos.push.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 读取模组 jar 的 fabric.mod.json 元数据，并判断是否命中推送黑名单。 */
public final class ModJar {

    private ModJar() {
    }

    public static Info read(Path jar) {
        return read(jar, List.of(), List.of(), List.of());
    }

    /**
     * @param blockedIdPrefixes  mod id 前缀黑名单
     * @param blockedJarKeywords jar 文件名 / 内部条目名关键字黑名单
     * @param blockedClassPrefixes jar 内类路径前缀黑名单
     */
    public static Info read(Path jar,
                            List<String> blockedIdPrefixes,
                            List<String> blockedJarKeywords,
                            List<String> blockedClassPrefixes) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }

            JsonObject root;
            try (InputStream in = zip.getInputStream(entry);
                 InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                root = JsonParser.parseReader(reader).getAsJsonObject();
            }

            String id = root.has("id") && root.get("id").isJsonPrimitive()
                    ? root.get("id").getAsString() : null;
            String environment = root.has("environment") && root.get("environment").isJsonPrimitive()
                    ? root.get("environment").getAsString() : "*";
            String name = root.has("name") && root.get("name").isJsonPrimitive()
                    ? root.get("name").getAsString() : (id == null ? jar.getFileName().toString() : id);

            String version = root.has("version") && root.get("version").isJsonPrimitive()
                    ? root.get("version").getAsString() : "";

            java.util.Map<String, String> depends = new java.util.LinkedHashMap<>();
            if (root.has("depends") && root.get("depends").isJsonObject()) {
                for (java.util.Map.Entry<String, JsonElement> e : root.getAsJsonObject("depends").entrySet()) {
                    String spec = e.getValue() != null && e.getValue().isJsonPrimitive()
                            ? e.getValue().getAsString() : "*";
                    depends.put(e.getKey(), spec);
                }
            }

            String blocked = blockedReason(jar, id, depends.keySet(),
                    blockedIdPrefixes, blockedJarKeywords, blockedClassPrefixes);

            return new Info(id, version, environment, name, java.util.Map.copyOf(depends), blocked);
        } catch (Exception e) {
            return null;
        }
    }

    private static String blockedReason(Path jar, String id, Set<String> depends,
                                        List<String> blockedIdPrefixes,
                                        List<String> blockedJarKeywords,
                                        List<String> blockedClassPrefixes) {
        String fileName = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        String idLower = id == null ? "" : id.toLowerCase(Locale.ROOT);

        if (blockedIdPrefixes != null) {
            for (String prefix : blockedIdPrefixes) {
                if (prefix == null || prefix.isBlank()) {
                    continue;
                }
                String p = prefix.toLowerCase(Locale.ROOT);
                if (idLower.startsWith(p)) {
                    return "mod id 命中黑名单（" + prefix + "）";
                }
                for (String dep : depends) {
                    if (dep.toLowerCase(Locale.ROOT).startsWith(p)) {
                        return "依赖受限模组（" + dep + "）";
                    }
                }
            }
        }

        if (blockedJarKeywords != null) {
            for (String keyword : blockedJarKeywords) {
                if (keyword == null || keyword.isBlank()) {
                    continue;
                }
                if (fileName.contains(keyword.toLowerCase(Locale.ROOT))) {
                    return "jar 文件名命中黑名单（" + keyword + "）";
                }
            }
        }

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String entryName = entries.nextElement().getName().toLowerCase(Locale.ROOT);

                if (blockedClassPrefixes != null) {
                    for (String prefix : blockedClassPrefixes) {
                        if (prefix == null || prefix.isBlank()) {
                            continue;
                        }
                        String p = prefix.toLowerCase(Locale.ROOT).replace('.', '/');
                        if (entryName.startsWith(p)) {
                            return "包含受限类（" + prefix + "）";
                        }
                    }
                }

                if (blockedJarKeywords != null) {
                    for (String keyword : blockedJarKeywords) {
                        if (keyword == null || keyword.isBlank()) {
                            continue;
                        }
                        if (entryName.contains(keyword.toLowerCase(Locale.ROOT))) {
                            return "包含受限组件（" + keyword + "）";
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return null;
    }

    public record Info(String id, String version, String environment, String name,
                       java.util.Map<String, String> depends, String blockedReason) {
        public boolean isServerOnly() {
            return "server".equalsIgnoreCase(environment);
        }

        public boolean isBlocked() {
            return blockedReason != null && !blockedReason.isBlank();
        }
    }
}
