package com.app.civify.talent;

import lombok.RequiredArgsConstructor;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix="civify.talent", name={"enabled","pilot"}, havingValue="true")
public class ArchivePreview {
    private final JdbcTemplate db;
    private final ObjectProvider<S3Client> clients;
    private Semaphore permits = new Semaphore(2);

    @Value("${civify.talent.preview.concurrency:2}")
    void concurrency(int limit) {
        permits = new Semaphore(Math.max(1, limit));
    }
    @Value("${civify.talent.archive:false}") private boolean enabled;
    @Value("${civify.r2.enabled:true}") private boolean storage;
    @Value("${civify.r2.bucket:civify}") private String bucket;

    private static final int LIMIT = 5_242_880;
    private static final String OWNED = """
        FROM stored_files f JOIN users u ON u.id=f.user_id
        WHERE f.user_id=? AND f.user_id>0 AND NOT f.is_deleted AND NOT u.is_deleted
        AND u.status='ACTIVE' AND u.is_email_verified AND f.bucket_name=?
        AND f.file_size BETWEEN 1 AND 5242880 AND f.file_hash ~ '^[0-9a-f]{64}$'
        AND lower(f.file_name) ~ '[.](pdf|docx)$'
        """;
    private static final List<String> SKILLS = List.of("Java","JavaScript","TypeScript","Python","C++","C#",
        "Spring Boot","Spring","React","Angular","Vue","Node.js","Next.js","PHP","Laravel","Go","Kotlin",
        "Swift","Flutter","PostgreSQL","MySQL","SQL","MongoDB","Redis","Docker","Kubernetes","AWS","Azure",
        "Git","Linux","Excel","Power BI","Figma","تحليل البيانات","إدارة المشاريع","التسويق الرقمي");

    public List<Map<String,Object>> list(long user) {
        if (!enabled || !storage || clients.getIfAvailable()==null) return List.of();
        return db.queryForList("SELECT f.id::text AS id,f.file_name AS name "+OWNED+" ORDER BY f.id DESC",user,bucket);
    }

    record FileRef(String key,String hash,int size,boolean pdf) {}

    public List<String> preview(long user,long id) {
        S3Client client = enabled && storage ? clients.getIfAvailable() : null;
        if (client == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var ref = db.query("SELECT f.storage_key,f.file_hash,f.file_size,lower(f.file_name) "+OWNED+" AND f.id=?",
            (rs,n) -> new FileRef(rs.getString(1),rs.getString(2),rs.getInt(3),rs.getString(4).endsWith(".pdf")),
            user,bucket,id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!permits.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try (var stream = client.getObject(r -> r.bucket(bucket).key(ref.key()).range("bytes=0-"+LIMIT))) {
            byte[] bytes = stream.readNBytes(LIMIT+1);
            if (bytes.length != ref.size() || !MessageDigest.isEqual(HexFormat.of().parseHex(ref.hash()),
                    MessageDigest.getInstance("SHA-256").digest(bytes)))
                throw new IllegalArgumentException();
            return extract(bytes,ref.pdf());
        } catch (Exception failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        } finally {
            permits.release();
        }
    }

    // Preview only. Do not call the normal parser, which archives uploads.
    public List<String> recent(MultipartFile file) {
        String name=Objects.toString(file.getOriginalFilename(),"").toLowerCase(Locale.ROOT);
        if (file.isEmpty() || file.getSize()>LIMIT || !(name.endsWith(".pdf") || name.endsWith(".docx")))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (!permits.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try (var stream=file.getInputStream()) {
            byte[] bytes=stream.readNBytes(LIMIT+1);
            if (bytes.length>LIMIT) throw new IllegalArgumentException();
            return extract(bytes,name.endsWith(".pdf"));
        } catch (Exception failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        } finally {
            permits.release();
        }
    }

    private static List<String> extract(byte[] bytes,boolean isPdf) throws java.io.IOException {
            String text;
            if (isPdf) {
                try (var pdf = Loader.loadPDF(bytes)) {
                    if (pdf.isEncrypted() || pdf.getNumberOfPages()>15) throw new IllegalArgumentException();
                    text = new PDFTextStripper().getText(pdf);
                }
            } else {
                try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
                    text = doc.getParagraphs().stream().map(p -> p.getText()).collect(Collectors.joining("\n"));
                }
            }
            return suggest(text);
    }

    static List<String> suggest(String text) {
        if (text.length()>100_000) throw new IllegalArgumentException();
        return SKILLS.stream().filter(s -> Pattern.compile("(?iu)(?<![\\p{L}\\d])"+Pattern.quote(s)+"(?![\\p{L}\\d])")
            .matcher(text).find()).toList();
    }
}
