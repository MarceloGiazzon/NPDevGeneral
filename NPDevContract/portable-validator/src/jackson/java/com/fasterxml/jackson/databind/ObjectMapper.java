package com.fasterxml.jackson.databind;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.*;
import com.npdev.dsl.v1.parser.JsonText;
import java.io.*;
import java.nio.charset.StandardCharsets;
public class ObjectMapper {
    public JsonNode readTree(String s) throws JsonProcessingException { return Json.read(s); }
    public JsonNode readTree(byte[] b) throws IOException { return Json.read(JsonText.decode(b)); }
    public JsonNode readTree(InputStream in) throws IOException { return readTree(in.readAllBytes()); }
    public JsonNode readTree(File f) throws IOException { try (InputStream in = new FileInputStream(f)) { return readTree(in); } }
    public ObjectNode createObjectNode() { return JsonNodeFactory.instance.objectNode(); }
    public ArrayNode createArrayNode() { return JsonNodeFactory.instance.arrayNode(); }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T valueToTree(Object v) { return (T) Json.tree(v); }
    @SuppressWarnings("unchecked") public <T> T convertValue(Object v, Class<T> t) { return (T) Json.plain(Json.tree(v)); }
    @SuppressWarnings("unchecked") public <T> T readValue(String s, Class<T> t) throws JsonProcessingException { return (T) Json.plain(Json.read(s)); }
    public String writeValueAsString(Object v) throws JsonProcessingException { return Json.write(Json.tree(v), false); }
    public byte[] writeValueAsBytes(Object v) throws JsonProcessingException { return writeValueAsString(v).getBytes(StandardCharsets.UTF_8); }
    public ObjectMapper enable(SerializationFeature f) { return this; }
    public ObjectMapper enable(DeserializationFeature f) { return this; }
    public ObjectMapper disable(SerializationFeature f) { return this; }
    public ObjectMapper configure(SerializationFeature f, boolean on) { return this; }
    public ObjectMapper configure(DeserializationFeature f, boolean on) { return this; }
    public ObjectWriter writerWithDefaultPrettyPrinter() { return new ObjectWriter(); }
    public static final class ObjectWriter {
        public String writeValueAsString(Object v) throws JsonProcessingException { return Json.write(Json.tree(v), true); }
    }
}
