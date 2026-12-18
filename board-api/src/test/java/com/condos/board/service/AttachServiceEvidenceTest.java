package com.condos.board.service;

import com.condos.board.api.dto.CompleteUploadDto;
import com.condos.board.api.model.TaskCommentDoc;
import com.condos.board.files.FileStorageService;
import com.condos.board.model.AttachmentDoc;
import com.condos.board.model.AttachmentPhase;
import com.condos.board.model.Board;
import com.condos.board.repository.AttachmentRepo;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.TaskCommentRepo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S7 BE-1 (quién/cuándo), BE-2 (fase antes/después) y BE-3 (autor del comentario desde el JWT). */
class AttachServiceEvidenceTest {

    FileStorageService files = mock(FileStorageService.class);
    BoardRepository boards = mock(BoardRepository.class);
    AttachmentRepo attachments = mock(AttachmentRepo.class);
    TaskCommentRepo comments = mock(TaskCommentRepo.class);
    AttachService service;

    @BeforeEach
    void setUp() {
        service = new AttachService(files, boards, attachments, comments);
        ReflectionTestUtils.setField(service, "publicApiBase", "http://api");
        var b = new Board(); b.id = "A1"; b.orgId = "A";
        when(boards.findById("A1")).thenReturn(Optional.of(b));
        when(files.requireTaskAttachment(anyString(), eq("A"), anyString()))
                .thenReturn(new FileStorageService.StoredObject("orgs/A/task-attachment/x.jpg", "image/jpeg", 10L));
        when(attachments.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(comments.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
    }

    @Test
    void completeStoresPhaseAndAuthor() {
        var dto = service.complete("A1", "t1",
                new CompleteUploadDto(null, "orgs/A/task-attachment/x.jpg", "x", 1, AttachmentPhase.BEFORE), "luis").block();
        assertThat(dto.phase()).isEqualTo(AttachmentPhase.BEFORE);
        assertThat(dto.createdBy()).isEqualTo("luis");
        assertThat(dto.createdAt()).isNotNull();
        var other = service.complete("A1", "t1",
                new CompleteUploadDto(null, "orgs/A/task-attachment/x.jpg", "x", 1), "luis").block();
        assertThat(other.phase()).isNull();
    }

    @Test
    void listReturnsWhoWhenAndPhase() {
        var at = Instant.parse("2026-12-16T16:20:00Z");
        when(attachments.findByTaskIdAndRemovedAtIsNull(eq("t1"), any())).thenReturn(Flux.just(AttachmentDoc.builder()
                .id("a1").taskId("t1").key("k").contentType("image/png").size(5L)
                .createdAt(at).createdBy("luis").phase(AttachmentPhase.AFTER).build()));
        var list = service.listAttachments("t1", 0, 20).collectList().block();
        assertThat(list).singleElement().satisfies(a -> {
            assertThat(a.createdAt()).isEqualTo(at);
            assertThat(a.createdBy()).isEqualTo("luis");
            assertThat(a.phase()).isEqualTo(AttachmentPhase.AFTER);
        });
    }

    @Test
    void invalidPhaseIsRejectedOnDeserialization() {
        // Valor fuera del enum → error de lectura del body (Spring MVC lo responde 400).
        assertThatThrownBy(() -> new ObjectMapper().readValue("{\"key\":\"k\",\"phase\":\"DURING\"}", CompleteUploadDto.class))
                .isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void commentAuthorComesFromCaller() {
        service.addComment("t1", "sub-123", "Listo").block();
        var captor = ArgumentCaptor.forClass(TaskCommentDoc.class);
        verify(comments).save(captor.capture());
        assertThat(captor.getValue().getAuthorId()).isEqualTo("sub-123");
    }
}
