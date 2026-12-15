package com.firewalldo.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.firewalldo.portal.MindMapAccess.Access;
import com.firewalldo.portal.SessionService.Actor;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * V1.2.07 — arquivos do Mapa mental (imagens, anexos, áudio e vídeo).
 * Envio em partes (até 3 MB cada) para mostrar progresso, cancelar e tentar de novo sem recomeçar.
 * O arquivo só fica disponível depois de conferido (tamanho, SHA-256, tipo e assinatura). Ficam no PostgreSQL.
 */
@RestController
@RequestMapping("/api/mind-maps/{id}/assets")
class MindMapFilesController {
    static final int CHUNK = 3 * 1024 * 1024;
    static final long MAP_LIMIT = 200L * 1024 * 1024;
    record Type(String kind, long max, String... extensions) {}
    private static final Map<String, Type> TYPES = new LinkedHashMap<>();
    static {
        TYPES.put("image/png", new Type("imagem", 10L << 20, "png"));
        TYPES.put("image/jpeg", new Type("imagem", 10L << 20, "jpg", "jpeg"));
        TYPES.put("image/webp", new Type("imagem", 10L << 20, "webp"));
        TYPES.put("image/gif", new Type("imagem", 10L << 20, "gif"));
        TYPES.put("audio/mpeg", new Type("audio", 50L << 20, "mp3"));
        TYPES.put("audio/wav", new Type("audio", 50L << 20, "wav"));
        TYPES.put("video/mp4", new Type("video", 50L << 20, "mp4"));
        TYPES.put("application/pdf", new Type("arquivo", 20L << 20, "pdf"));
        TYPES.put("application/vnd.openxmlformats-officedocument.wordprocessingml.document", new Type("arquivo", 20L << 20, "docx"));
        TYPES.put("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", new Type("arquivo", 20L << 20, "xlsx"));
        TYPES.put("application/vnd.openxmlformats-officedocument.presentationml.presentation", new Type("arquivo", 20L << 20, "pptx"));
        TYPES.put("text/plain", new Type("arquivo", 20L << 20, "txt"));
        TYPES.put("text/csv", new Type("arquivo", 20L << 20, "csv"));
        TYPES.put("application/zip", new Type("arquivo", 20L << 20, "zip"));
    }

    private final Store db;
    private final MindMapAccess access;
    MindMapFilesController(Store db, MindMapAccess access) { this.db = db; this.access = access; }

    /** Limites efetivos, para o portal mostrar antes do envio. */
    @GetMapping("/limits")
    Map<String, Object> limits(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID map = Input.id(id);
        access.view(actor, map);
        Long used = db.sql.queryForObject("SELECT COALESCE(sum(b.size),0) FROM mind_map_blobs b WHERE b.id IN (SELECT blob_id FROM mind_map_assets WHERE map_id=?)", Long.class, map);
        List<Map<String, Object>> types = new ArrayList<>();
        TYPES.forEach((mime, t) -> types.add(Map.of("mime", mime, "kind", t.kind(), "max", t.max(), "extensions", List.of(t.extensions()))));
        return Map.of("mapLimit", MAP_LIMIT, "used", used == null ? 0 : used, "perTopic", 20, "chunk", CHUNK, "types", types);
    }

    /** Começa um envio. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> start(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        access.edit(actor, map);
        var f = new Input(body);
        f.only("name", "mime", "size", "sha256");
        String name = f.text("name", 1, 255).replaceAll("[\\\\/\\p{Cntrl}]", "_");
        String mime = f.text("mime", 3, 120).toLowerCase(Locale.ROOT);
        Type type = TYPES.get(mime);
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (type == null || !Arrays.asList(type.extensions()).contains(ext)) throw ApiError.invalid("Formato não aceito: " + name + ". Use imagens (PNG, JPEG, WEBP, GIF), MP3, WAV, MP4, PDF, DOCX, XLSX, PPTX, TXT, CSV ou ZIP.");
        JsonNode sizeNode = body.path("size");
        if (!sizeNode.canConvertToLong() || !sizeNode.isIntegralNumber()) throw ApiError.invalid("Tamanho inválido.");
        long size = sizeNode.asLong();
        if (size < 1 || size > type.max()) throw ApiError.invalid("“" + name + "” passa do limite de " + (type.max() >> 20) + " MB para este tipo de arquivo.");
        String sha = f.text("sha256", 64, 64).toLowerCase(Locale.ROOT);
        if (!sha.matches("[0-9a-f]{64}")) throw ApiError.invalid("Verificação do arquivo inválida.");
        db.lock(470077L);
        Long used = db.sql.queryForObject("SELECT COALESCE(sum(b.size),0) FROM mind_map_blobs b WHERE b.id IN (SELECT blob_id FROM mind_map_assets WHERE map_id=?)", Long.class, map);
        if ((used == null ? 0 : used) + size > MAP_LIMIT) throw ApiError.invalid("Armazenamento do mapa cheio (limite de 200 MB por mapa). Remova arquivos que não usa mais ou divida o mapa.");
        UUID blob = UUID.randomUUID(), asset = UUID.randomUUID();
        int chunks = (int) ((size + CHUNK - 1) / CHUNK);
        db.sql.update("INSERT INTO mind_map_blobs(id,size,sha256,mime,chunk_size,chunk_count,created_by) VALUES(?,?,?,?,?,?,?)", blob, size, sha, mime, CHUNK, chunks, actor.id());
        db.sql.update("INSERT INTO mind_map_assets(id,map_id,blob_id,name,kind,mime,size,created_by) VALUES(?,?,?,?,?,?,?,?)", asset, map, blob, name, type.kind(), mime, size, actor.id());
        return Map.of("id", asset.toString(), "chunkSize", CHUNK, "chunks", chunks, "kind", type.kind());
    }

    /** Envia (ou reenvia) uma parte. */
    @PutMapping("/{assetId}/chunks/{n}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void chunk(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String assetId, @PathVariable int n, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        access.edit(actor, map);
        new Input(body).only("data");
        var blob = pending(map, Input.id(assetId));
        int count = ((Number) blob.get("chunk_count")).intValue();
        long size = ((Number) blob.get("size")).longValue();
        if (n < 0 || n >= count) throw ApiError.invalid("Parte inválida.");
        byte[] data;
        try { data = Base64.getDecoder().decode(body.path("data").asText("")); }
        catch (IllegalArgumentException error) { throw ApiError.invalid("Parte inválida."); }
        long expected = n < count - 1 ? CHUNK : size - (long) CHUNK * (count - 1);
        if (data.length != expected) throw ApiError.invalid("Parte com tamanho inesperado.");
        db.sql.update("INSERT INTO mind_map_blob_chunks(blob_id,n,data) VALUES(?,?,?) ON CONFLICT(blob_id,n) DO UPDATE SET data=EXCLUDED.data", blob.get("id"), n, data);
    }

    /** Conclui o envio: confere tamanho, SHA-256 e assinatura antes de liberar o arquivo. */
    @PostMapping("/{assetId}/complete")
    @Transactional
    JsonNode complete(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String assetId) {
        UUID map = Input.id(id);
        access.edit(actor, map);
        UUID asset = Input.id(assetId);
        var blob = pending(map, asset);
        UUID blobId = (UUID) blob.get("id");
        int count = ((Number) blob.get("chunk_count")).intValue();
        Integer have = db.sql.queryForObject("SELECT count(*) FROM mind_map_blob_chunks WHERE blob_id=?", Integer.class, blobId);
        if (have == null || have != count) throw ApiError.invalid("Faltam partes do arquivo. Tente enviar de novo.");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (Exception e) { throw new IllegalStateException(e); }
        byte[][] first = new byte[1][];
        long[] total = { 0 };
        for (int i = 0; i < count; i++) {
            byte[] part = db.sql.queryForObject("SELECT data FROM mind_map_blob_chunks WHERE blob_id=? AND n=?", byte[].class, blobId, i);
            if (part == null) throw ApiError.invalid("Faltam partes do arquivo.");
            if (i == 0) first[0] = part;
            total[0] += part.length;
            digest.update(part);
        }
        if (total[0] != ((Number) blob.get("size")).longValue()) throw ApiError.invalid("Tamanho do arquivo não confere.");
        if (!HexFormat.of().formatHex(digest.digest()).equals(blob.get("sha256"))) throw ApiError.invalid("O arquivo chegou corrompido. Tente enviar de novo.");
        if (!signature(first[0], (String) blob.get("mime"))) throw ApiError.invalid("O conteúdo do arquivo não corresponde ao formato informado.");
        db.sql.update("UPDATE mind_map_blobs SET state='pronto' WHERE id=?", blobId);
        return one(map, asset);
    }

    /** Cancela um envio ainda não concluído. Arquivos concluídos saem do mapa ao serem removidos dos tópicos. */
    @DeleteMapping("/{assetId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void cancel(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String assetId) {
        UUID map = Input.id(id);
        access.edit(actor, map);
        var blob = pending(map, Input.id(assetId));
        db.sql.update("DELETE FROM mind_map_assets WHERE id=?", Input.id(assetId));
        db.sql.update("DELETE FROM mind_map_blobs WHERE id=? AND NOT EXISTS(SELECT 1 FROM mind_map_assets WHERE blob_id=?)", blob.get("id"), blob.get("id"));
    }

    @GetMapping("/{assetId}/info")
    JsonNode info(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String assetId) {
        UUID map = Input.id(id);
        access.view(actor, map);
        return one(map, Input.id(assetId));
    }

    /**
     * Abre ou baixa o arquivo, em partes (aceita Range para áudio e vídeo).
     * Ver no portal basta acesso ao mapa; baixar (download=1) exige permissão de exportação.
     */
    @GetMapping("/{assetId}")
    ResponseEntity<StreamingResponseBody> content(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String assetId,
                                                  @RequestParam(name = "download", required = false) String download,
                                                  @RequestHeader(name = HttpHeaders.RANGE, required = false) String range) {
        UUID map = Input.id(id);
        Access a = access.view(actor, map);
        boolean attachment = download != null;
        if (attachment && !a.export()) throw ApiError.forbidden();
        var rows = db.sql.queryForList("""
            SELECT a.name, a.mime, b.id AS blob, b.size, b.chunk_size FROM mind_map_assets a JOIN mind_map_blobs b ON b.id=a.blob_id
            WHERE a.map_id=? AND a.id=? AND b.state='pronto'""", map, Input.id(assetId));
        if (rows.isEmpty()) throw ApiError.missing("Arquivo indisponível.");
        var row = rows.get(0);
        String name = (String) row.get("name");
        String mime = (String) row.get("mime");
        UUID blob = (UUID) row.get("blob");
        long size = ((Number) row.get("size")).longValue();
        int chunk = ((Number) row.get("chunk_size")).intValue();
        long start = 0, end = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            try {
                String[] parts = range.substring(6).split("-", -1);
                if (parts[0].isEmpty()) { long last = Long.parseLong(parts[1]); start = Math.max(0, size - last); }
                else { start = Long.parseLong(parts[0]); if (!parts[1].isEmpty()) end = Math.min(size - 1, Long.parseLong(parts[1])); }
                if (start > end || start >= size) {
                    return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).header(HttpHeaders.CONTENT_RANGE, "bytes */" + size).build();
                }
                partial = true;
            } catch (NumberFormatException ignored) { start = 0; end = size - 1; }
        }
        final long from = start, to = end;
        StreamingResponseBody stream = (OutputStream out) -> {
            for (int n = (int) (from / chunk); n <= (int) (to / chunk); n++) {
                byte[] part = db.sql.queryForObject("SELECT data FROM mind_map_blob_chunks WHERE blob_id=? AND n=?", byte[].class, blob, n);
                if (part == null) break;
                long partStart = (long) n * chunk;
                int off = (int) Math.max(0, from - partStart);
                int len = (int) (Math.min(part.length - 1, to - partStart) - off + 1);
                if (len > 0) out.write(part, off, len);
            }
            out.flush();
        };
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        boolean inline = !attachment && (mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/") || mime.equals("application/pdf") || mime.startsWith("text/"));
        var response = ResponseEntity.status(partial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
            .header(HttpHeaders.CONTENT_TYPE, mime.startsWith("text/") ? mime + "; charset=utf-8" : mime)
            .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(to - from + 1))
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .header("X-Content-Type-Options", "nosniff")
            // PDF não aceita "sandbox" no visualizador do navegador; os demais tipos ficam isolados.
            .header("Content-Security-Policy", "default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'" + (mime.equals("application/pdf") ? "" : "; sandbox"))
            .header(HttpHeaders.CONTENT_DISPOSITION, (inline ? "inline" : "attachment") + "; filename*=UTF-8''" + encoded);
        if (partial) response.header(HttpHeaders.CONTENT_RANGE, "bytes " + from + "-" + to + "/" + size);
        return response.body(stream);
    }

    private Map<String, Object> pending(UUID map, UUID asset) {
        var rows = db.sql.queryForList("""
            SELECT b.id, b.size, b.sha256, b.mime, b.chunk_count, b.state FROM mind_map_assets a JOIN mind_map_blobs b ON b.id=a.blob_id
            WHERE a.map_id=? AND a.id=? FOR UPDATE OF b""", map, asset);
        if (rows.isEmpty()) throw ApiError.missing("Envio não encontrado.");
        if (!"enviando".equals(rows.get(0).get("state"))) throw ApiError.invalid("Este arquivo já foi concluído.");
        return rows.get(0);
    }

    private JsonNode one(UUID map, UUID asset) {
        return db.require("Arquivo não encontrado.", """
            SELECT jsonb_build_object('id',a.id,'name',a.name,'kind',a.kind,'mime',a.mime,'size',a.size,'state',b.state,
              'createdAt',a.created_at,'createdByName',m.name)
            FROM mind_map_assets a JOIN mind_map_blobs b ON b.id=a.blob_id LEFT JOIN members m ON m.id=a.created_by
            WHERE a.map_id=? AND a.id=?""", map, asset);
    }

    /** Assinatura do início do arquivo (formatos de texto: sem bytes nulos no começo). */
    static boolean signature(byte[] b, String mime) {
        if (b == null || b.length == 0) return false;
        return switch (mime) {
            case "image/png" -> starts(b, 0x89, 'P', 'N', 'G');
            case "image/jpeg" -> starts(b, 0xFF, 0xD8, 0xFF);
            case "image/gif" -> starts(b, 'G', 'I', 'F', '8');
            case "image/webp" -> starts(b, 'R', 'I', 'F', 'F') && b.length > 11 && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
            case "audio/mpeg" -> starts(b, 'I', 'D', '3') || (b.length > 1 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0);
            case "audio/wav" -> starts(b, 'R', 'I', 'F', 'F') && b.length > 11 && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E';
            case "video/mp4" -> b.length > 7 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
            case "application/pdf" -> starts(b, '%', 'P', 'D', 'F');
            case "application/zip",
                 "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                 "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                 "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> starts(b, 'P', 'K', 3, 4) || starts(b, 'P', 'K', 5, 6);
            case "text/plain", "text/csv" -> { for (int i = 0; i < Math.min(b.length, 4096); i++) if (b[i] == 0) yield false; yield true; }
            default -> false;
        };
    }

    private static boolean starts(byte[] b, int... sig) {
        if (b.length < sig.length) return false;
        for (int i = 0; i < sig.length; i++) if ((b[i] & 0xFF) != sig[i]) return false;
        return true;
    }
}
