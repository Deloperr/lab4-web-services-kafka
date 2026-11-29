package com.example.service;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Response;

@Path("/translate")
@Produces("text/plain; charset=UTF-8")
public class TranslationResource {
    private static final Map<String, String> DICTIONARY = dictionary();

    @GET
    public Response translate(@QueryParam("text") String text) {
        if (text == null || text.isBlank() || text.length() > 512) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Введите слово или фразу длиной до 512 символов.").build();
        }

        String key = text.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        String translation = DICTIONARY.get(key);
        if (translation == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity("Такого слова или фразы пока нет в словаре.").build();
        }
        return Response.ok(translation).build();
    }

    private static Map<String, String> dictionary() {
        Map<String, String> russianToEnglish = Map.ofEntries(
                Map.entry("привет", "hello"),
                Map.entry("до свидания", "goodbye"),
                Map.entry("спасибо", "thank you"),
                Map.entry("пожалуйста", "please"),
                Map.entry("да", "yes"),
                Map.entry("нет", "no"),
                Map.entry("доброе утро", "good morning"),
                Map.entry("добрый день", "good afternoon"),
                Map.entry("добрый вечер", "good evening"),
                Map.entry("спокойной ночи", "good night"),
                Map.entry("как дела?", "how are you?"),
                Map.entry("меня зовут", "my name is"),
                Map.entry("добро пожаловать", "welcome"),
                Map.entry("я не понимаю", "i don't understand"),
                Map.entry("до встречи", "see you"),
                Map.entry("привет, мир!", "hello, world!"),
                Map.entry("время", "time"),
                Map.entry("книга", "book"),
                Map.entry("дом", "house"),
                Map.entry("вода", "water"),
                Map.entry("друг", "friend"),
                Map.entry("школа", "school"),
                Map.entry("кошка", "cat"),
                Map.entry("собака", "dog"),
                Map.entry("город", "city"),
                Map.entry("перевод", "translation"));
        Map<String, String> bothDirections = new HashMap<>(russianToEnglish);
        russianToEnglish.forEach((russian, english) -> bothDirections.put(english, russian));
        return Map.copyOf(bothDirections);
    }
}
