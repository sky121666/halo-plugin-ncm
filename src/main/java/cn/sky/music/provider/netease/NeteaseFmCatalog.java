package cn.sky.music.provider.netease;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.model.MusicModels.FmCategory;
import cn.sky.music.spi.model.MusicModels.FmMode;
import cn.sky.music.spi.model.MusicModels.FmScene;
import cn.sky.music.spi.model.MusicModels.PersonalFmCatalog;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import java.util.List;

final class NeteaseFmCatalog {

    static final PersonalFmCatalog CATALOG = new PersonalFmCatalog(
        List.of(
            new FmMode("DEFAULT", "默认", false, List.of("moren", "mr")),
            new FmMode("FAMILIAR", "熟悉", false, List.of("shuxi", "sx")),
            new FmMode("EXPLORE", "探索", false, List.of("tansuo", "ts")),
            new FmMode("PUZZLE_MODE_RCMD", "拼图", false, List.of("pintu", "pt")),
            new FmMode("SCENE_RCMD", "场景", true, List.of("changjing", "cj"))
        ),
        List.of(
            scene("NIGHT_EMO", "mood", "伤感", "shanggan", "sg"),
            scene("CURE", "mood", "治愈", "zhiyu", "zy"),
            scene("CHEERFUL", "mood", "欢快", "huankuai", "hk"),
            scene("LYRICAL", "mood", "抒情", "shuqing", "sq"),
            scene("INSPIRATIONAL", "mood", "励志", "lizhi", "lz"),
            scene("RELAX", "mood", "放松", "fangsong", "fs"),
            scene("SWEET", "mood", "情歌", "qingge", "qg"),
            scene("EXERCISE", "activity", "运动", "yundong", "yd"),
            scene("FOCUS", "activity", "专注", "zhuanzhu", "zz"),
            scene("SLEEP_HELP", "activity", "助眠", "zhumian", "zm"),
            scene("TAKE_SHOWER", "activity", "洗澡", "xizao", "xz"),
            scene("COMMUTE", "activity", "出行", "chuxing", "cx"),
            scene("COFFEE_SHOP", "activity", "咖啡馆", "kafeiguan", "kfg"),
            scene("GAMES", "activity", "游戏", "youxi", "yx"),
            scene("DANCE", "activity", "舞蹈", "wudao", "wd"),
            scene("RAINY", "activity", "雨天", "yutian", "yt"),
            scene("RHYTHM_BLUES", "genre", "R&B", "rb", "randb"),
            scene("RAP", "genre", "说唱", "shuochang", "sc"),
            scene("K_POP", "genre", "K-Pop", "kpop"),
            scene("ELECTRONIC", "genre", "电音", "dianyin", "dy"),
            scene("ROCK", "genre", "摇滚", "yaogun", "yg"),
            scene("FOLK", "genre", "民谣", "minyao", "my"),
            scene("GUDIAN", "genre", "古典", "gudian", "gd"),
            scene("JAZZ", "genre", "爵士", "jueshi", "js"),
            scene("BLUE", "genre", "蓝调", "landiao", "ld"),
            scene("PUNK", "genre", "放克", "fangke", "fk"),
            scene("COUNTRY", "genre", "乡村乐", "xiangcunyue", "xcy"),
            scene("LIGHT", "genre", "轻音乐", "qingyinyue", "qyy"),
            scene("GUOFENG", "genre", "国风", "guofeng", "gf"),
            scene("MANYAO", "genre", "慢摇 DJ", "manyao", "manyaodj", "my"),
            scene("MUSICAL", "genre", "音乐剧", "yinyueju", "yyj"),
            scene("ACG", "genre", "二次元", "erciyuan", "ecy"),
            scene("JINGDIAN", "genre", "经典", "jingdian", "jd"),
            scene("ORIGINAL_MUSICIAL", "genre", "宝藏原创", "baozangyuanchuang", "bzyc"),
            scene("YINGSHI", "genre", "影视", "yingshi", "ys"),
            scene("CHINESE", "language", "华语", "huayu", "hy"),
            scene("ENGLISH", "language", "欧美", "oumei", "om"),
            scene("YUEYU", "language", "粤语", "yueyu", "yy"),
            scene("JAPANESE", "language", "日语", "riyu", "ry"),
            scene("FRANCH", "language", "法语", "fayu", "fy"),
            scene("LATIN", "language", "拉丁", "lading", "ld"),
            scene("GLOBAL", "language", "全球", "quanqiu", "qq")
        ),
        List.of(new FmCategory("mood", "情绪"), new FmCategory("activity", "场景"),
            new FmCategory("genre", "曲风"), new FmCategory("language", "语种")));

    private NeteaseFmCatalog() {
    }

    static void requireNoStation(String station) {
        if (station != null && !station.isBlank()) {
            throw new MusicException(MusicErrorCode.UNSUPPORTED_OPERATION, "网易云没有此私人 FM 电台");
        }
    }

    static String validate(PersonalFmRequest options) {
        if (options == null) {
            return "DEFAULT";
        }
        requireNoStation(options.station());
        String mode = options.mode();
        if (mode == null || mode.isBlank()) {
            return "DEFAULT";
        }
        if (CATALOG.modes().stream().noneMatch(entry -> mode.equals(entry.id()))) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "无效的网易云私人 FM 模式");
        }
        String scene = options.submode();
        if ("SCENE_RCMD".equals(mode) && scene != null && !scene.isBlank()
            && CATALOG.scenes().stream().noneMatch(entry -> scene.equals(entry.id()))) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "无效的网易云私人 FM 场景");
        }
        return mode;
    }

    private static FmScene scene(String id, String category, String label, String... keywords) {
        return new FmScene(id, category, label, List.of(keywords));
    }
}
