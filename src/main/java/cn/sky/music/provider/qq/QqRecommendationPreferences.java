package cn.sky.music.provider.qq;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChanges;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChoice;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceItem;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceLabel;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceOption;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceRatio;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferences;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferencesSaveResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;

/** The QQ preference page's initial JSON and the account's full-profile write. */
final class QqRecommendationPreferences {

    private static final String PAGE = "https://i.y.qq.com/n2/m/client/preferences_set_v2/index.html";
    private static final String USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) "
        + "AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 QQMusic/14.0";
    private static final int MAX_PAGE_BYTES = 1024 * 1024;
    private static final int MAX_DATA_CHARS = 512 * 1024;
    private static final int MAX_PROFILES = 32;
    private static final Pattern MARKER = Pattern.compile("__ssrFirstPageData__\\s*=\\s*\\{");
    private static final Pattern KEY = Pattern.compile("[0-9]{1,12}");
    private static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> ENTRIES = List.of("explore", "personal-fm", "daily");

    private final SafeHttpClient http;
    private final QqProvider provider;
    private final QqAccountWrites writes;

    QqRecommendationPreferences(SafeHttpClient http, QqProvider provider, QqAccountWrites writes) {
        this.http = http;
        this.provider = provider;
        this.writes = writes;
    }

    Mono<RecommendationPreferences> get(CallerContext ctx) {
        return Mono.defer(() -> {
            QqProvider.requireLibraryBinding(ctx);
            return readProfiles(ctx).map(rows -> new RecommendationPreferences(
                rows.stream().map(QqRecommendationPreferences::toPreference).toList(),
                label("这些偏好会影响 QQ 音乐的推荐歌曲"), ENTRIES));
        });
    }

    Mono<RecommendationPreferencesSaveResult> save(CallerContext ctx, RecommendationPreferenceChanges changes) {
        return Mono.defer(() -> {
            String uin = QqProvider.requireLibraryBinding(ctx);
            Map<String, Integer> updates = changesOf(changes);
            if (updates.isEmpty()) return Mono.just(new RecommendationPreferencesSaveResult(true));
            return writes.run(uin, () -> update(ctx, uin, updates));
        });
    }

    private Mono<RecommendationPreferencesSaveResult> update(CallerContext ctx, String uin, Map<String, Integer> updates) {
        return readProfiles(ctx).flatMap(current -> {
            var currentByKey = new LinkedHashMap<String, Profile>();
            current.forEach(profile -> currentByKey.put(profile.key(), profile));
            if (!currentByKey.keySet().containsAll(updates.keySet())) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unknown QQ preference"));
            }
            if (updates.entrySet().stream().allMatch(entry -> currentByKey.get(entry.getKey()).score() == entry.getValue())) {
                return Mono.just(new RecommendationPreferencesSaveResult(true));
            }
            if (current.stream().anyMatch(profile -> profile.black() == null)) {
                return Mono.error(badResponse("QQ did not provide all preference flags"));
            }
            List<Profile> expected = current.stream().map(row -> new Profile(row.key(), row.name(),
                updates.getOrDefault(row.key(), row.score()), row.black())).toList();
            var payload = expected.stream().map(row -> Map.of("Score", row.score(), "ProfileKey", row.key(),
                "IsAdjust", 0, "IsSetBlack", row.black() ? 1 : 0)).toList();
            return provider.accountMusicu(ctx, uin, "music.recommend.UserProfileSettingSvr", "SetUserProfile", Map.of("Profiles", payload))
                .then(Mono.defer(() -> readProfiles(ctx)
                    .map(after -> new RecommendationPreferencesSaveResult(matches(expected, after)))
                    .onErrorReturn(new RecommendationPreferencesSaveResult(false))));
        });
    }

    private static boolean matches(List<Profile> expected, List<Profile> actual) {
        return expected.size() == actual.size() && expected.stream().allMatch(want -> actual.stream()
            .anyMatch(row -> want.key().equals(row.key()) && want.score() == row.score() && want.black().equals(row.black())));
    }

    private Mono<List<Profile>> readProfiles(CallerContext ctx) {
        var headers = Map.of("Cookie", List.of(QqProvider.credentialCookie(ctx)), "User-Agent", List.of(USER_AGENT));
        return http.execute(SafeHttpClient.Request.get(PAGE, headers, null))
            .switchIfEmpty(Mono.error(badResponse("QQ preference page did not respond")))
            .map(response -> {
                int status = response.status();
                if (status == 401) throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "QQ credential rejected");
                if (status == 429) throw new MusicException(MusicErrorCode.RATE_LIMITED, "QQ preference page rate limited");
                if (status >= 500) throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "QQ preference page HTTP " + status);
                if (status < 200 || status >= 300 || response.body() == null || response.body().length > MAX_PAGE_BYTES) {
                    throw badResponse("Invalid QQ preference page response");
                }
                return profiles(readInitialJson(response.body()));
            });
    }

    private static JsonNode readInitialJson(byte[] bytes) {
        try {
            String html = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var marker = MARKER.matcher(html);
            if (!marker.find()) throw badResponse("QQ preference page is missing profile data");
            int start = marker.end() - 1;
            if (marker.find()) throw badResponse("QQ preference page has conflicting profile data");
            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            for (int i = start; i < Math.min(html.length(), start + MAX_DATA_CHARS); i++) {
                char c = html.charAt(i);
                if (inString) {
                    if (escaped) escaped = false;
                    else if (c == '\\') escaped = true;
                    else if (c == '"') inString = false;
                } else if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    return JSON.readTree(html.substring(start, i + 1));
                }
            }
        } catch (IOException ignored) {
            throw badResponse("QQ returned malformed preference data");
        }
        throw badResponse("QQ preference data is incomplete or too large");
    }

    private static List<Profile> profiles(JsonNode page) {
        JsonNode codeNode = page.path("code");
        int code = codeNode.intValue();
        if (!codeNode.isIntegralNumber() || !codeNode.canConvertToInt() || (code != 0 && code != 1)) {
            throw badResponse("QQ preference page rejected the read");
        }
        JsonNode rows = page.path("data").path("ProfileScore");
        if (!rows.isArray() || rows.size() > MAX_PROFILES) throw badResponse("QQ preference profiles are missing");
        Map<String, Profile> result = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            String key = row.path("ProfileKey").textValue();
            String name = row.path("ProfileName").textValue();
            JsonNode score = row.path("CurrentScore");
            JsonNode black = row.path("IsBlack");
            if (key == null || !KEY.matcher(key).matches() || name == null || !score.isIntegralNumber()
                || !score.canConvertToInt() || !isScore(score.intValue()) || result.containsKey(key)) {
                throw badResponse("QQ returned an invalid preference profile");
            }
            result.put(key, new Profile(key, name, score.intValue(), black.isBoolean() ? black.booleanValue() : null));
        }
        return new ArrayList<>(result.values());
    }

    private static Map<String, Integer> changesOf(RecommendationPreferenceChanges changes) {
        Map<String, Integer> updates = new LinkedHashMap<>();
        changes.choices().forEach((key, value) -> {
            if (!value.matches("[0-9]{1,3}")) throw invalidChange();
            addUpdate(updates, key, Integer.parseInt(value));
        });
        changes.ratios().forEach((key, value) -> {
            if (!Double.isFinite(value) || value != Math.rint(value) || value < 0 || value > 100) throw invalidChange();
            addUpdate(updates, key, value.intValue());
        });
        return updates;
    }

    private static void addUpdate(Map<String, Integer> updates, String key, int value) {
        if (!KEY.matcher(key).matches() || !isScore(value) || updates.size() >= MAX_PROFILES
            || updates.putIfAbsent(key, value) != null) throw invalidChange();
    }

    private static RecommendationPreferenceItem toPreference(Profile row) {
        boolean familiarity = row.key().equals("10008");
        if (familiarity || row.key().equals("10009")) {
            String current = row.score() < 50 ? "25" : row.score() > 50 ? "75" : "50";
            var options = List.of(new RecommendationPreferenceOption("25", label(familiarity ? "更探索" : "更伤感")),
                new RecommendationPreferenceOption("50", label("保持现状")),
                new RecommendationPreferenceOption("75", label(familiarity ? "更熟悉" : "更欢快")));
            return new RecommendationPreferenceChoice(row.key(), label(row.name()), options, current, "50");
        }
        return new RecommendationPreferenceRatio(row.key(), label(row.name()), 1, 99, 50, 4.0,
            Math.min(99, Math.max(1, row.score())));
    }

    private static RecommendationPreferenceLabel label(String name) {
        return new RecommendationPreferenceLabel(null, name);
    }

    private static boolean isScore(int score) {
        return score >= 0 && score <= 100;
    }

    private static MusicException invalidChange() {
        return new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid QQ recommendation preference change");
    }

    private static MusicException badResponse(String message) {
        return new MusicException(MusicErrorCode.PROTOCOL_ERROR, message);
    }

    private record Profile(String key, String name, int score, Boolean black) {
    }
}
