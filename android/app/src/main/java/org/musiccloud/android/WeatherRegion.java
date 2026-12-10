package org.musiccloud.android;

import android.net.Uri;

import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;

record WeatherRegion(String level, JSONObject metadata) {
    static WeatherRegion from(JSONObject option, String expectedLevel) {
        String level = text(option, "level");
        if (!level.equals("country") && !level.equals("province") && !level.equals("city") && !level.equals("district")) level = expectedLevel;
        return new WeatherRegion(level, option);
    }

    String name() { return first(text(metadata, "native_name"), text(metadata, "name"), label()); }
    String label() { return first(text(metadata, "label"), text(metadata, "name"), text(metadata, "value")); }
    String adcode() { return text(metadata, "adcode"); }
    String key() { return first(adcode(), text(metadata, "value"), name()); }

    boolean hasChildren() {
        return !metadata.optBoolean("terminal") && metadata.optBoolean("has_children", !nextLevel().isEmpty());
    }

    String nextLevel() {
        String next = text(metadata, "next_level");
        if (!next.isEmpty()) return next;
        return switch (level) {
            case "country" -> "province";
            case "province" -> metadata.optBoolean("is_direct_admin") ? "district" : "city";
            case "city" -> metadata.optBoolean("has_children") ? "district" : "";
            default -> "";
        };
    }

    boolean matches(String filter) {
        if (filter.isEmpty()) return true;
        for (String name : new String[]{label(), name(), text(metadata, "english_name"), text(metadata, "country_code"), adcode()}) {
            if (name.toLowerCase(Locale.ROOT).contains(filter)) return true;
        }
        return false;
    }

    static String optionsPath(List<WeatherRegion> path) {
        StringBuilder query = new StringBuilder("/api/regions?format=options");
        for (WeatherRegion parent : path) {
            query.append('&').append(parent.level).append('=').append(Uri.encode(parent.key()));
        }
        return query.toString();
    }

    static String displayPath(List<WeatherRegion> path) {
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        for (WeatherRegion item : path) labels.add(item.label());
        return String.join(" › ", labels);
    }

    static JSONObject payload(List<WeatherRegion> path) {
        WeatherRegion selected = path.get(path.size() - 1);
        JSONObject place = selected.metadata;
        String country = name(path, "country");
        String province = name(path, "province");
        String city = first(name(path, "city"), province, country);
        return json("country", country, "province", province, "city", city, "district", name(path, "district"),
                "country_adcode", code(path, "country"), "province_adcode", code(path, "province"),
                "city_adcode", code(path, "city"), "district_adcode", code(path, "district"),
                "location_name", selected.name(), "location_adcode", selected.adcode(), "location_level", selected.level,
                "location_source", text(place, "source"), "location_center", text(place, "center"),
                "location_country_code", first(text(place, "country_code"), text(path.get(0).metadata, "country_code")),
                "location_geoname_id", text(place, "geoname_id"), "location_timezone", text(place, "timezone"),
                "location_latitude", place.opt("latitude"), "location_longitude", place.opt("longitude"));
    }

    private static String name(List<WeatherRegion> path, String level) {
        for (WeatherRegion item : path) if (level.equals(item.level)) return item.name();
        return "";
    }

    private static String code(List<WeatherRegion> path, String level) {
        for (WeatherRegion item : path) if (level.equals(item.level)) return item.adcode();
        return "";
    }

    static String profilePath(JSONObject profile) {
        String location = text(profile, "LocationName");
        if ("country".equals(text(profile, "LocationLevel"))) return first(location, text(profile, "Country"));
        String sar = sarName(profile);
        String[] fields = sar.isEmpty()
                ? new String[]{text(profile, "Country"), text(profile, "Province"), text(profile, "City"), text(profile, "District"), location}
                : new String[]{text(profile, "Country"), sar, first(text(profile, "District"), location)};
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        for (String field : fields) if (!field.isEmpty()) parts.add(field);
        return String.join(" › ", parts);
    }

    static String weatherPath(JSONObject profile) {
        String name = first(text(profile, "LocationName"), text(profile, "District"), text(profile, "City"));
        String code = text(profile, "LocationAdcode");
        String country = text(profile, "LocationCountryCode");
        boolean usesAdcode = "CN".equals(country) || "中国".equals(text(profile, "Country"))
                || "amap".equals(text(profile, "LocationSource"));
        if (!usesAdcode || !code.matches("[0-9]{6}")) code = "";
        if (name.isEmpty() && code.isEmpty()) return "";
        return "/api/weather?city=" + Uri.encode(name) + "&adcode=" + Uri.encode(code) + "&country_code=" + Uri.encode(country);
    }

    private static String regionCode(JSONObject profile) {
        return first(text(profile, "ProvinceAdcode"), text(profile, "LocationAdcode"));
    }

    private static String sarName(JSONObject profile) {
        String region = regionCode(profile);
        String country = text(profile, "LocationCountryCode");
        if ("HK".equals(country) || (region.matches("81[0-9]{4}") && "中国".equals(text(profile, "Country")))) return "香港特别行政区";
        if ("MO".equals(country) || (region.matches("82[0-9]{4}") && "中国".equals(text(profile, "Country")))) return "澳门特别行政区";
        return "";
    }

    private static String first(String... values) {
        for (String value : values) if (!value.isEmpty()) return value;
        return "";
    }
}
