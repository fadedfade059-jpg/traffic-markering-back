package ru.trafficmarkering.brand;

import ru.trafficmarkering.model.application.Platform;
import java.util.*;

record BrandInput(Map<String,Object> data) {
    static void check(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException(reason);
    }
    static Map<String,Object> map(Object... fields) {
        var result = new LinkedHashMap<String,Object>();
        for (int i=0; i<fields.length; i+=2) result.put((String)fields[i],fields[i+1]);
        return result;
    }
    String field(String key, String fallback, int limit) {
        Object raw = data.getOrDefault(key, fallback);
        check(raw instanceof String && raw.toString().length()<=limit, "Проверьте поле «"+key+"», максимум "+limit+" символов");
        return raw.toString().strip();
    }
    String required(String key, int limit) {
        String value = field(key, "", limit);
        check(!value.isBlank(), "Заполните поле «"+key+"»");
        return value;
    }
    UUID id(String key) {
        try { return UUID.fromString(required(key,36)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Проверьте выбор «"+key+"»"); }
    }
    long number(String key, long min, long max) {
        try {
            long value = Long.parseLong(String.valueOf(data.get(key)));
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("Укажите целое число от "+min+" до "+max+" в поле «"+key+"»");
    }
    boolean flag(String key, boolean fallback) {
        Object value = data.getOrDefault(key, fallback);
        check(value instanceof Boolean, "Некорректный переключатель");
        return (boolean)value;
    }
    List<String> list(String key, int max) {
        Object raw = data.get(key);
        check(raw instanceof List<?> values && values.size()<=max, "Допустимо до "+max+" элементов");
        return ((List<?>)raw).stream().map(String::valueOf).distinct().toList();
    }
    static Platform platform(String value) {
        return Platform.acceptingVideos().stream().filter(p->p.name().equals(value)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("Выберите площадку"));
    }
}
