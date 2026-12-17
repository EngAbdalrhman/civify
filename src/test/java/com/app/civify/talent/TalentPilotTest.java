package com.app.civify.talent;

import com.app.civify.repository.resume.ResumeRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.core.ResponseInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TalentPilotTest {
    private void checkArchive(JdbcTemplate db) throws Exception {
        db.execute("""
            CREATE TABLE stored_files(id bigint,user_id bigint,file_name text,file_hash text,file_size bigint,
                storage_key text,bucket_name text,is_deleted boolean DEFAULT false)
            """);
        var out = new ByteArrayOutputStream();
        try (var doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("demo@example.test Java PostgreSQL");
            doc.write(out);
        }
        byte[] bytes=out.toByteArray();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        db.update("""
            INSERT INTO stored_files(id,user_id,file_name,file_hash,file_size,storage_key,bucket_name)
            VALUES (1,1,'demo.docx',?,?,'synthetic','test')
            """,hash,bytes.length);
        var s3=mock(S3Client.class);
        var beans=new StaticListableBeanFactory();
        beans.addBean("s3",s3);
        var archive=new ArchivePreview(db,beans.getBeanProvider(S3Client.class));
        ReflectionTestUtils.setField(archive,"enabled",true);
        ReflectionTestUtils.setField(archive,"storage",true);
        ReflectionTestUtils.setField(archive,"bucket","test");
        assertEquals(List.of("Java","PostgreSQL"),archive.recent(
            new org.springframework.mock.web.MockMultipartFile("file","latest.docx","application/octet-stream",bytes)));
        assertTrue(archive.list(2).isEmpty());
        assertThrows(ResponseStatusException.class,()->archive.preview(2,1));
        verifyNoInteractions(s3);
        when(s3.getObject(org.mockito.ArgumentMatchers.<java.util.function.Consumer<
            software.amazon.awssdk.services.s3.model.GetObjectRequest.Builder>>any()))
            .thenAnswer(call -> new ResponseInputStream<>(GetObjectResponse.builder().build(),new ByteArrayInputStream(bytes)));
        assertEquals(List.of("Java","PostgreSQL"),archive.preview(1,1));
        db.update("UPDATE stored_files SET file_hash=repeat('0',64)");
        assertThrows(ResponseStatusException.class,()->archive.preview(1,1));
    }

    @Test void rejectsInvalidEmbeddings() {
        assertThrows(IllegalArgumentException.class, () -> TalentIndexer.encode(new float[1][383]));
        assertThrows(IllegalArgumentException.class, () -> TalentIndexer.encode(new float[1][384]));
        var vector = new float[1][384];
        vector[0][2] = Float.NaN;
        assertThrows(IllegalArgumentException.class, () -> TalentIndexer.encode(vector));
        vector[0][2] = 1;
        assertTrue(TalentIndexer.encode(vector).startsWith("{0.0, 0.0, 1.0,"));
    }

    @Test void archiveOnlyReturnsKnownSkills() {
        assertEquals(List.of("JavaScript","C++","تحليل البيانات"),
            ArchivePreview.suggest("Demo Name 123456789 JavaScript C++ تحليل البيانات"));
    }

    // Only run against an empty, disposable local PostgreSQL with vector installed.
    @Test
    @EnabledIfEnvironmentVariable(named="TALENT_TEST_PORT",matches="[0-9]+")
    void pilotCycle() throws Exception {
        String url="jdbc:postgresql://127.0.0.1:"+System.getenv("TALENT_TEST_PORT")+"/postgres?sslmode=disable&prepareThreshold=0";
        try (var data=new SingleConnectionDataSource(url,"postgres","",true)) {
            var conn=data.getConnection();
            conn.setAutoCommit(false);
            try {
                var db=new JdbcTemplate(data);
                db.execute("CREATE TABLE users(id bigint PRIMARY KEY,email text,status text DEFAULT 'ACTIVE',is_email_verified boolean DEFAULT true,is_deleted boolean DEFAULT false)");
                db.execute("INSERT INTO users(id,email) SELECT i, 'demo'||i||'@example.test' FROM generate_series(1,5) i");
                checkArchive(db);
                db.execute("CREATE TABLE groups(id int PRIMARY KEY,name text)");
                db.execute("INSERT INTO groups VALUES (1,'Super Admin')");
                db.execute("CREATE TABLE permissions(id serial PRIMARY KEY,name text,description text,category text)");
                db.execute("CREATE TABLE group_permissions(group_id int,permission_id int)");
                for (String file:List.of("V43__private_talent_profiles.sql","V44__talent_pilot.sql",
                        "V45__separate_talent_permissions.sql","V46__editable_talent_publications.sql"))
                    ScriptUtils.executeSqlScript(conn,new ClassPathResource("db/migration/"+file));
                var profiles=new TalentService(mock(ResumeRepository.class),db);
                var pilot=new TalentPilot(db);
                var worker=new TalentIndexer(db) {
                    @Override String embed(String input) {
                        assertTrue(input.startsWith("passage: ") || input.startsWith("query: "));
                        float[] v=new float[384];
                        v[0]=1;
                        return Arrays.toString(v).replace('[','{').replace(']','}');
                    }
                };
                ReflectionTestUtils.setField(worker,"model","synthetic-v1");
                var facts=new TalentService.Facts("Engineer","Java, SQL","Developer");
                profiles.save(1,new TalentService.Edit(0,facts,null));
                assertThrows(ResponseStatusException.class,()->pilot.publish(1,new TalentPilot.Grant(1,"talent-v2",true,"EG")));
                profiles.approve(1,new TalentService.Approval(1));
                pilot.register(2,new TalentPilot.Registration("Pilot","https://example.test","EG"));
                var criteria=new TalentPilot.Criteria("Engineer","Java backend","Java, Docker");
                assertThrows(ResponseStatusException.class,()->pilot.createJob(2,criteria));
                var company=(UUID)pilot.companies().getFirst().get("id");
                assertThrows(ResponseStatusException.class,()->pilot.decide(2,new TalentPilot.Decision(company,true,"EG")));
                pilot.decide(3,new TalentPilot.Decision(company,true,"FR"));
                pilot.decide(3,new TalentPilot.Decision(company,true,"EG"));
                assertEquals("EG",pilot.companies().getFirst().get("country"));
                UUID job=pilot.createJob(2,criteria);
                worker.tick();
                assertTrue(pilot.results(2,job).isEmpty());
                assertThrows(ResponseStatusException.class,()->pilot.publish(1,new TalentPilot.Grant(2,"discovery-v1",true,"EG")));
                assertThrows(ResponseStatusException.class,()->pilot.publish(1,new TalentPilot.Grant(2,"talent-v2",false,"EG")));
                assertThrows(ResponseStatusException.class,()->pilot.publish(1,new TalentPilot.Grant(2,"talent-v2",true,"ZZ")));
                pilot.publish(1,new TalentPilot.Grant(2,"talent-v2",true,"EG"));
                assertTrue(pilot.results(2,job).isEmpty());
                worker.tick();
                assertTrue(pilot.results(2,job).isEmpty());
                assertEquals(1,pilot.recommendations(1).size());
                var grant=new TalentPilot.Sharing(db.queryForObject("SELECT id FROM talent.publications WHERE user_id=1",UUID.class),
                    2,"talent-v2",true);
                assertThrows(ResponseStatusException.class,()->pilot.share(5,grant));
                pilot.share(1,grant);
                pilot.register(4,new TalentPilot.Registration("Other","https://other.test","FR"));
                pilot.decide(3,new TalentPilot.Decision(db.queryForObject("SELECT id FROM talent.companies WHERE owner_id=4",UUID.class),true,"FR"));
                UUID frenchJob=pilot.createJob(4,criteria);
                worker.tick();
                assertTrue(pilot.results(4,frenchJob).isEmpty());
                assertEquals(1,pilot.recommendations(1).size());
                profiles.save(5,new TalentService.Edit(0,facts,null));
                profiles.approve(5,new TalentService.Approval(1));
                pilot.publish(5,new TalentPilot.Grant(2,"talent-v2",true,"FR"));
                worker.tick();
                pilot.share(5,new TalentPilot.Sharing(db.queryForObject("SELECT id FROM talent.publications WHERE user_id=5",UUID.class),
                    2,"talent-v2",true));
                assertEquals(1,pilot.results(4,frenchJob).size());
                assertEquals(1,pilot.results(2,job).size());
                assertEquals(0,db.queryForObject("""
                    SELECT count(*) FROM talent.contacts a JOIN talent.publications p ON p.id=a.publication_id
                    JOIN talent.jobs j ON j.id=a.job_id JOIN talent.companies c ON c.id=j.company_id
                    WHERE c.country<>p.country
                    """,Integer.class));
                assertThrows(ResponseStatusException.class,()->pilot.results(4,job));
                var match=pilot.results(2,job).getFirst();
                assertEquals(List.of("docker"),match.unknown());
                assertEquals(50,match.coverage());
                assertNull(match.email());
                var invite=new TalentPilot.Action(match.ref(),"INVITE");
                assertThrows(ResponseStatusException.class,()->pilot.act(4,invite));
                pilot.act(2,new TalentPilot.Action(match.ref(),"SAVE"));
                pilot.act(2,invite);
                assertThrows(ResponseStatusException.class,()->pilot.act(2,invite));
                assertEquals(1,((List<?>)pilot.dashboard(1).get("invitations")).size());
                var accept=new TalentPilot.Action(match.ref(),"ACCEPTED");
                assertThrows(ResponseStatusException.class,()->pilot.respond(5,accept));
                pilot.respond(1,accept);
                assertEquals("demo1@example.test",pilot.results(2,job).getFirst().email());
                pilot.respond(1,new TalentPilot.Action(match.ref(),"REVOKED"));
                assertNull(pilot.results(2,job).getFirst().email());
                pilot.decide(3,new TalentPilot.Decision(company,false,null));
                assertThrows(ResponseStatusException.class,()->pilot.results(2,job));
                pilot.decide(3,new TalentPilot.Decision(company,true,"EG"));
                pilot.hide(1);
                assertEquals(1,pilot.recommendations(1).size());
                assertTrue(pilot.results(2,job).isEmpty());
                assertEquals(2,((List<?>)pilot.dashboard(2).get("withdrawals")).size());
                pilot.share(1,grant);
                assertNotEquals(match.ref(),pilot.results(2,job).getFirst().ref());
                // Drafts and approvals do not hide the published revision until applied.
                profiles.save(1,new TalentService.Edit(2,new TalentService.Facts("Senior Engineer","Java, SQL, Docker","Developer"),null));
                assertFalse(pilot.results(2,job).isEmpty());
                profiles.approve(1,new TalentService.Approval(3));
                assertEquals(50,pilot.results(2,job).getFirst().coverage());
                assertThrows(ResponseStatusException.class,()->pilot.update(1,new TalentPilot.Grant(4,"talent-v2",true,"FR")));
                pilot.update(1,new TalentPilot.Grant(4,"talent-v2",true,"EG"));
                assertTrue(pilot.results(2,job).isEmpty());
                worker.tick();
                assertEquals(100,pilot.results(2,job).getFirst().coverage());
                pilot.withdraw(1,false);
                assertTrue(pilot.recommendations(1).isEmpty());
                assertTrue(pilot.results(2,job).isEmpty());
                assertThrows(ResponseStatusException.class,()->pilot.act(2,invite));
                pilot.withdraw(1,true);
                pilot.withdraw(5,true);
                assertEquals(0,db.queryForObject("SELECT count(*) FROM talent.profile_versions",Integer.class));
            } finally {
                conn.rollback();
            }
        }
    }
}
