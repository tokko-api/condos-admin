package com.condos.board.service;

import com.condos.board.api.model.TaskCommentDoc;
import com.condos.board.files.FileStorageService;
import com.condos.board.repository.AttachmentRepo;
import com.condos.board.repository.BoardRepository;
import com.condos.board.repository.TaskCommentRepo;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S7 BE-3 (SEC-11): el autor del comentario sale de quien llama (JWT), nunca del body. */
class AttachServiceEvidenceTest {

    TaskCommentRepo comments = mock(TaskCommentRepo.class);
    AttachService service = new AttachService(mock(FileStorageService.class), mock(BoardRepository.class),
            mock(AttachmentRepo.class), comments);

    @Test
    void commentAuthorComesFromCaller() {
        when(comments.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        service.addComment("t1", "sub-123", "Listo").block();
        var captor = ArgumentCaptor.forClass(TaskCommentDoc.class);
        verify(comments).save(captor.capture());
        assertThat(captor.getValue().getAuthorId()).isEqualTo("sub-123");
    }
}
