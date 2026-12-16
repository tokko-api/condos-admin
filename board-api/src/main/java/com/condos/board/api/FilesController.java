package com.condos.board.api;

import com.condos.board.files.FileStorageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * S2-04 (SEC-04): archivos aislados por organización.
 * <ul>
 *   <li>{@code POST /condos/api/files} (multipart): el SERVIDOR genera la key
 *       {@code orgs/{orgId}/{purpose}/...}; responde 201 {@code {key, fileName, contentType, size}}.</li>
 *   <li>{@code GET /condos/api/files/{key}}: autorización resuelta desde la key; descarga como attachment.</li>
 * </ul>
 * Ya no existen {@code POST/PUT /condos/api/files/**} con key elegida por el cliente (→ 405).
 * La autorización fina vive en {@link FileStorageService}; aquí solo se exige autenticación.
 */
@RestController
@RequestMapping("/condos/api/files")
@RequiredArgsConstructor
public class FilesController {

    private static final String BASE = "/condos/api/files/";
    private final FileStorageService files;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<FileStorageService.UploadResult> upload(@RequestParam("file") MultipartFile file,
                                                                  @RequestParam("orgId") String orgId,
                                                                  @RequestParam("purpose") String purpose,
                                                                  @RequestParam(value = "unitId", required = false) String unitId,
                                                                  @RequestParam(value = "boardId", required = false) String boardId,
                                                                  Authentication authentication) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(files.upload(authentication, orgId, purpose, unitId, boardId, file));
    }

    @GetMapping("/**")
    @PreAuthorize("isAuthenticated()")
    public void download(HttpServletRequest req, HttpServletResponse resp, Authentication authentication) {
        files.download(authentication, extractKey(req), resp);
    }

    /** La key se toma del URI crudo (sin decodificar): un %2e/%2F no se convierte en ruta. */
    static String extractKey(HttpServletRequest req) {
        String uri = req.getRequestURI().substring(req.getContextPath().length());
        return uri.startsWith(BASE) ? uri.substring(BASE.length()) : "";
    }
}
