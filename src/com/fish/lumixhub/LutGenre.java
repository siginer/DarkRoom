package com.fish.lumixhub;

import java.util.Locale;

/**
 * 官方 LUT 的展示分类。
 *
 * <p>官方接口的 {@code genre_code} 不同版本时有时无（有的只给 {@code genre.name}，
 * 有的两者都空），所以这里做两层兜底：</p>
 * <ol>
 *   <li>官方给了分类就用官方的（{@code genreName} 直接命中，或 {@code genreCode} 已知映射）；</li>
 *   <li>没给就按标题 + 作者关键词推断，日/英/中三种写法都覆盖。</li>
 * </ol>
 *
 * <p>匹配顺序有意为之：先判「黑白」「电影感」这类强特征，再判题材。
 * 否则 "Monochrome Film" 会被「film」误归到复古胶片。</p>
 */
final class LutGenre {

    static final String ALL = "全部";
    static final String OTHER = "其他";

    /** 分类条展示顺序。 */
    static final String[] NAMES = {
            ALL, "人像", "风景", "街拍", "电影感", "黑白", "复古胶片", "美食", "夜景"
    };

    /** 强特征优先匹配（顺序不能乱）。 */
    private static final String[][] RULES = {
            // 黑白
            {"黑白", "monochrome", "mono", "b&w", "bw ", "black and white", "black & white",
                    "noir", "grayscale", "greyscale", "黑白", "モノクロ", "モノトーン"},
            // 电影感
            {"电影感", "cinema", "cinematic", "movie", "anamorphic", "teal", "orange&teal",
                    "bleach bypass", "blockbuster", "电影", "シネマ", "映画"},
            // 复古胶片
            {"复古胶片", "retro", "vintage", "film", "analog", "analogue", "kodak", "fuji",
                    "polaroid", "lomo", "grain", "复古", "胶片", "菲林", "フィルム", "レトロ"},
            // 人像
            {"人像", "portrait", "people", "person", "face", "skin", "wedding", "bridal",
                    "selfie", "makeup", "人像", "人物", "女性", "男性", "ポートレート", "人物"},
            // 美食
            {"美食", "food", "dish", "cuisine", "cafe", "coffee", "dessert", "美食", "食物",
                    "料理", "フード", "カフェ"},
            // 夜景
            {"夜景", "night", "dusk", "evening", "neon", "midnight", "夜", "夜景", "ナイト", "夜景"},
            // 街拍
            {"街拍", "street", "urban", "city", "town", "suburb", "街", "城市", "都市",
                    "ストリート", "街角"},
            // 风景
            {"风景", "landscape", "nature", "sky", "mountain", "sea", "ocean", "forest",
                    "beach", "sunset", "sunrise", "cloud", "earth", "season",
                    "spring", "summer", "autumn", "fall", "winter",
                    "风景", "自然", "山", "海", "空",
                    "景色", "夕日", "ランドスケープ", "四季", "春", "夏", "秋", "冬"},
    };

    private LutGenre() { }

    /** 给一个 item 定分类（结果写回 {@code it.genre}）。 */
    static String resolve(LutOfficial.Item it) {
        if (it == null) return OTHER;
        if (it.genre != null && !it.genre.isEmpty()) return it.genre;
        String g = guess(it);
        it.genre = g;
        return g;
    }

    private static String guess(LutOfficial.Item it) {
        // 1) 官方直接给了分类名，能对上我们这 8 类就直接用
        String official = (it.genreName == null ? "" : it.genreName).trim();
        if (!official.isEmpty()) {
            for (String n : NAMES) {
                if (n.equals(ALL)) continue;
                if (n.equals(official) || official.contains(n)) return n;
            }
        }
        // 2) 官方只给了 genre_code：先原样比，再当关键词比
        String code = (it.genreCode == null ? "" : it.genreCode).trim().toLowerCase(Locale.US);
        if (!code.isEmpty()) {
            for (String n : NAMES) {
                if (n.equals(ALL)) continue;
                if (code.equals(n)) return n;
            }
        }
        // 3) 关键词推断（标题 + 作者 + 官方分类名与码，一起当文本搜）
        StringBuilder sb = new StringBuilder();
        sb.append(it.title == null ? "" : it.title).append(' ')
                .append(it.creator == null ? "" : it.creator).append(' ')
                .append(official).append(' ').append(code);
        String text = sb.toString().toLowerCase(Locale.US);
        for (String[] rule : RULES) {
            String name = rule[0];
            for (int i = 1; i < rule.length; i++) {
                if (text.contains(rule[i])) return name;
            }
        }
        return OTHER;
    }
}
