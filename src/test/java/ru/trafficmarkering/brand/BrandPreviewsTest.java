package ru.trafficmarkering.brand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.core.sync.RequestBody;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BrandPreviewsTest {
    @Test
    void createsShortSilentCopyAndPublishesOnlyAfterStorage(@TempDir Path temp) throws Exception {
        var db=mock(JdbcTemplate.class);
        var s3=mock(S3Client.class);
        var queue=new BrandPreviews(db,s3);
        ReflectionTestUtils.setField(queue,"bucket","it");
        ReflectionTestUtils.setField(queue,"ffmpeg","ffmpeg");
        UUID id=UUID.randomUUID();
        String key="brand/source.mp4";
        String preview="brand-previews/"+id+".mp4";
        when(db.queryForList(contains("with due"))).thenReturn(List.of(Map.of("id",id,"file_key",key)));
        Path input=temp.resolve("source.mp4");
        var fixture=new ProcessBuilder("ffmpeg","-v","error","-nostdin","-f","lavfi","-i",
                "testsrc2=s=360x640:r=12:d=4","-threads","1","-c:v","libx264","-preset","ultrafast",input.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(fixture.waitFor(30,TimeUnit.SECONDS)).isTrue();
        assertThat(fixture.exitValue()).isZero();
        when(s3.getObject(any(GetObjectRequest.class),any(Path.class))).thenAnswer(inv->{
            Files.copy(input,inv.getArgument(1,Path.class));
            return null;
        });
        doAnswer(inv->{
            PutObjectRequest req=inv.getArgument(0);
            assertThat(req.key()).isEqualTo(preview);
            Path copy=temp.resolve("copy.mp4");
            try(var in=inv.getArgument(1,RequestBody.class).contentStreamProvider().newStream()) {
                Files.copy(in,copy);
            }
            assertThat(Files.size(copy)).isBetween(1L,Files.size(input)-1);
            return null;
        }).when(s3).putObject(any(PutObjectRequest.class),any(RequestBody.class));
        assertThat(queue.next()).isTrue();
        verify(db).update(contains("set preview_key"),eq(preview),eq(id),eq(key));
        queue.close();
    }

    @Test
    void noWorkAndBadUploadsDoNotPublishTheOriginal() {
        var db=mock(JdbcTemplate.class);
        var s3=mock(S3Client.class);
        var queue=new BrandPreviews(db,s3);
        assertThat(queue.next()).isFalse();
        when(db.queryForList(contains("with due"))).thenReturn(List.of(Map.of("id",UUID.randomUUID(),"file_key","brand/missing.webm")));
        when(s3.getObject(any(GetObjectRequest.class),any(Path.class))).thenThrow(new IllegalStateException());
        assertThat(queue.next()).isTrue();
        verify(db,never()).update(anyString(),any(),any(),any());
        queue.close();
    }
}
