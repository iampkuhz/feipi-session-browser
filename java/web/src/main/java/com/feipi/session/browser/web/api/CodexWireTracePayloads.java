package com.feipi.session.browser.web.api;

import static com.feipi.session.browser.web.api.CodexWireTrace.JSON;
import static com.feipi.session.browser.web.api.CodexWireTrace.field;

import com.fasterxml.jackson.databind.JsonNode;
import io.airlift.compress.MalformedInputException;
import io.airlift.compress.zstd.ZstdInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 按 v3 的编号分片和片段引用解码，不从诊断包接收文件名。 */
final class CodexWireTracePayloads {
  private static final int MAX_BYTES = 12 * 1024 * 1024;
  private static final int MAX_PARTS = 2048;
  private static final int MAX_RECORDS = 32768;
  private static final Pattern RAW_ID = Pattern.compile("raw_payload:[1-9][0-9]{0,17}");
  private final Path directory;
  private final JsonNode references;
  private final Map<Integer, Map<String, ByteBuffer>> shards = new HashMap<>();
  private int remaining = MAX_BYTES * 2;

  CodexWireTracePayloads(Path bundle, JsonNode references) {
    directory = bundle.resolve("payloads");
    this.references = references;
  }

  JsonNode read(String id, String kind) throws IOException {
    var ref = references.path(id);
    if (!kind.equals(field(ref.path("kind"), "type")))
      throw new IOException("Invalid trace payload kind");
    var out = new ByteArrayOutputStream();
    append(ref, id, out, 0);
    JsonNode node = JSON.readTree(out.toByteArray());
    if (node == null || !node.isObject()) throw new IOException("Invalid trace payload");
    return node;
  }

  JsonNode readPrepared(String id) {
    if (id.isEmpty()) return JSON.missingNode();
    try {
      return read(id, "prepared_prompt");
    } catch (IOException | MalformedInputException ignored) {
      return JSON.missingNode();
    }
  }

  private void append(JsonNode ref, String id, ByteArrayOutputStream out, int depth)
      throws IOException {
    if (!RAW_ID.matcher(id).matches()
        || !id.equals(field(ref, "raw_payload_id"))
        || (ref.has("capture") && !"complete".equals(field(ref.path("capture"), "status")))
        || depth > 4) throw new IOException("Invalid trace payload reference");
    byte[] raw = record(ref.path("shard"), id);
    JsonNode parts = ref.path("parts");
    if (parts.isMissingNode() || parts.isArray() && parts.isEmpty()) {
      write(out, raw);
      return;
    }
    if (!parts.isArray() || parts.size() > MAX_PARTS) throw new IOException("Invalid trace parts");
    JsonNode layout = JSON.readTree(raw);
    if (layout == null || !layout.isArray() || layout.size() != parts.size() + 1)
      throw new IOException("Invalid trace layout");
    for (int i = 0; i < layout.size(); i++) {
      JsonNode fragment = layout.path(i);
      if (!fragment.isTextual()) throw new IOException("Invalid trace fragment");
      write(out, fragment.textValue().getBytes(StandardCharsets.UTF_8));
      if (i < parts.size()) {
        JsonNode part = parts.path(i);
        append(part, field(part, "raw_payload_id"), out, depth + 1);
      }
    }
  }

  private static void write(ByteArrayOutputStream out, byte[] bytes) throws IOException {
    if (bytes.length > MAX_BYTES - out.size())
      throw new IOException("Trace payload limit exceeded");
    out.writeBytes(bytes);
  }

  private byte[] record(JsonNode shard, String id) throws IOException {
    if (!shard.isIntegralNumber()
        || !shard.canConvertToInt()
        || shard.intValue() < 1
        || shard.intValue() > 999999) throw new IOException("Invalid trace shard");
    int index = shard.intValue();
    Map<String, ByteBuffer> records = shards.get(index);
    if (records == null) {
      records = readShard(index);
      shards.put(index, records);
    }
    ByteBuffer data = records.get(id);
    if (data == null) throw new IOException("Trace record missing");
    var cursor = data.duplicate();
    byte[] bytes = new byte[cursor.remaining()];
    cursor.get(bytes);
    return bytes;
  }

  private Map<String, ByteBuffer> readShard(int index) throws IOException {
    Path path = directory.resolve(String.format(Locale.ROOT, "%06d.zst", index));
    int limit = Math.min(remaining, MAX_BYTES);
    if (limit <= 0 || CodexWireTrace.fileSize(path, MAX_BYTES) < 0)
      throw new IOException("Trace shard unavailable");
    try (var file = CodexWireTrace.open(path);
        var zstd = new ZstdInputStream(file)) {
      byte[] inflated = zstd.readNBytes(limit + 1);
      if (inflated.length > limit) throw new IOException("Trace shard limit exceeded");
      remaining -= inflated.length;
      return parseShard(inflated);
    }
  }

  private static Map<String, ByteBuffer> parseShard(byte[] bytes) throws IOException {
    var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    Map<String, ByteBuffer> records = new HashMap<>();
    while (buffer.hasRemaining()) {
      if (buffer.remaining() < Short.BYTES + Long.BYTES || records.size() == MAX_RECORDS)
        throw new IOException("Invalid trace shard header");
      int idSize = Short.toUnsignedInt(buffer.getShort());
      long dataSize = buffer.getLong();
      if (idSize < 1 || idSize > 32 || dataSize < 0 || dataSize > buffer.remaining() - idSize)
        throw new IOException("Invalid trace record size");
      String id = new String(bytes, buffer.position(), idSize, StandardCharsets.UTF_8);
      buffer.position(buffer.position() + idSize);
      int length = Math.toIntExact(dataSize);
      if (!RAW_ID.matcher(id).matches()
          || records.putIfAbsent(id, buffer.slice(buffer.position(), length)) != null)
        throw new IOException("Invalid trace record identity");
      buffer.position(buffer.position() + length);
    }
    return records;
  }
}
