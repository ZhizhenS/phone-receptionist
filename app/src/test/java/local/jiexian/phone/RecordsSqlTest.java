package local.jiexian.phone;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import static org.junit.Assert.*;

public class RecordsSqlTest {
    private static String query(String sql)throws Exception{
        String name=System.getProperty("os.name").startsWith("Windows")?"sqlite3.exe":"sqlite3";
        Path sdkTool=Path.of(System.getProperty("test.android.sdk"),"platform-tools",name);
        Process process=new ProcessBuilder(Files.isRegularFile(sdkTool)?sdkTool.toString():name,
                "-batch","-bail",":memory:").redirectErrorStream(true).start();
        try(var input=process.getOutputStream()){input.write(sql.getBytes(StandardCharsets.UTF_8));}
        String result=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8).strip();
        assertEquals(result,0,process.waitFor());
        return result.replace("\r\n","\n");
    }

    @Test public void migrationUsesOnlyOriginalFinalSuffixAndSkipsEmbeddedNul()throws Exception{
        String setup="""
                CREATE TABLE calls(note TEXT NOT NULL);
                INSERT INTO calls VALUES ('原文'||char(10)||'需要机主回电：否'||char(10)||'需要机主回电：是'),
                    ('旧笔记'||char(10)||'需要机主回电：否'), ('x'||char(0)||'y'||char(10)||'需要机主回电：是');
                """;
        String checks="""
                SELECT callback,note='原文'||char(10)||'需要机主回电：否' FROM calls WHERE rowid=1;
                SELECT callback,note='旧笔记' FROM calls WHERE rowid=2;
                SELECT callback,hex(note)=hex('x'||char(0)||'y'||char(10)||'需要机主回电：是') FROM calls WHERE rowid=3;
                """;
        assertEquals("1|1\n0|1\n0|1",query(setup+Records.ADD_CALLBACK+";\n"+Records.MIGRATE_NOTES+";\n"+checks));
    }

    @Test public void recoveryEndsOnlyOrphansAndPreservesActiveAndFinishedRows()throws Exception{
        String setup="""
                CREATE TABLE calls(id TEXT PRIMARY KEY,started INTEGER,ended INTEGER,status TEXT);
                INSERT INTO calls VALUES ('active',10,0,'live'),('orphan',20,0,'live'),
                    ('no-start',0,0,'live'),('done',30,55,'done');
                .parameter init
                .parameter set ?1 99
                .parameter set ?2 active
                """;
        assertEquals("active|0|0\ndone|55|0\nno-start|99|1\norphan|20|1",
                query(setup+Records.RECOVER_ORPHANS+";\nSELECT id,ended,status='代接中断' FROM calls ORDER BY id;"));
    }
}
