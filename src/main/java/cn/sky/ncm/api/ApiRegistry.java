package cn.sky.ncm.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class ApiRegistry {

    private static final Pattern QUERY_FIELD = Pattern.compile("query\\.([\\p{javaLetterOrDigit}_$]+)");
    private final Map<String, ApiDef> apis;
    private final Map<String, Set<String>> declaredQueryFields = new LinkedHashMap<>();
    private final JsonNode documentation;

    public ApiRegistry() {
        JsonNode root = readResource("ncm-apis.json");
        Map<String, ApiDef> map = new LinkedHashMap<>();
        root.fields().forEachRemaining(e -> {
            JsonNode n = e.getValue();
            Map<String, String> fields = new LinkedHashMap<>();
            n.path("fields").fields().forEachRemaining(f -> fields.put(f.getKey(), f.getValue().asText()));
            List<String[]> pre = new ArrayList<>();
            n.path("pre").forEach(p -> pre.add(new String[] {p.path(0).asText(), p.path(1).asText()}));
            map.put(e.getKey(), new ApiDef(e.getKey(), n.path("tier").asText("admin"),
                n.path("status").asText("manual"), n.path("uri").asText(null),
                n.path("crypto").asText(""), n.path("checkToken").asText(""), fields, pre,
                n.path("post").asText(null)));
        });
        this.apis = Collections.unmodifiableMap(map);
        for (var def : apis.values()) {
            if ("ready".equals(def.status())) {
                var names = new HashSet<String>();
                collectQueryFields(def.uri(), names);
                def.fields().values().forEach(expr -> collectQueryFields(expr, names));
                def.pre().forEach(assignment -> collectQueryFields(assignment[1], names));
                declaredQueryFields.put(def.name(), Set.copyOf(names));
            }
        }
        this.documentation = readResource("ncm-api-docs.json");
    }

    private static void collectQueryFields(String expression, Set<String> names) {
        var matcher = QUERY_FIELD.matcher(expression);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
    }

    /** 声明式接口仅按真正读取的参数缓存。手写接口保留完整参数以区分结果。 */
    public Map<String, String> cacheQuery(ApiDef def, Map<String, String> query) {
        var used = declaredQueryFields.get(def.name());
        if (used == null || query.isEmpty()) {
            return query;
        }
        var result = new LinkedHashMap<String, String>();
        query.forEach((name, value) -> {
            if (used.contains(name)) result.put(name, value);
        });
        return result;
    }

    private static JsonNode readResource(String name) {
        try (InputStream in = ApiRegistry.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " not found");
            }
            return new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String description(String name) {
        return documentation.path(name).path("description").asText("");
    }

    public Map<String, String> parameters(String name) {
        Map<String, String> parameters = new LinkedHashMap<>();
        documentation.path(name).path("parameters").fields()
            .forEachRemaining(e -> parameters.put(e.getKey(), e.getValue().asText()));
        return parameters;
    }

    /** 支持 song_url_v1、song-url-v1 两种写法。 */
    public Optional<ApiDef> find(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(apis.getOrDefault(name, apis.get(name.replace('-', '_'))));
    }

    public Collection<ApiDef> all() {
        return apis.values();
    }
}
