package com.condos.user.api;

import com.condos.user.dto.CreateUserRequest;
import com.condos.user.model.UserRole;
import com.condos.user.security.JwtAuth;
import com.condos.user.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static com.condos.user.api.Dtos.*;

@RestController
@RequestMapping("/condos/api/user")
@RequiredArgsConstructor
public class UserController {

    private final UserService service;
    private final JwtAuth jwtAuth;
    // S7-05 (S7-REV-03): el SUPERVISOR solo ve a los condóminos de sus condominios (staff de la org sí).
    private final com.condos.user.service.SupervisorUserScope supervisorScope;

    @PostMapping("/users")
    @PreAuthorize("""
    @jwtAuth.isSuperadmin(authentication) or
    (
      @jwtAuth.hasRoleInOrg(authentication, #req.orgId, {'ADMINISTRADOR'})
      and (#req.role?.name() == 'SUPERVISOR' or #req.role?.name() == 'OPERATIVO' or #req.role?.name() == 'CONDOMINO')
    ) or
    (
      @jwtAuth.hasRoleInOrg(authentication, #req.orgId, {'SUPERVISOR'})
      and (#req.role?.name() == 'OPERATIVO' or #req.role?.name() == 'CONDOMINO')
    )
""")
    public UserSummary create(org.springframework.security.core.Authentication authentication,
                              @RequestBody CreateUserRequest req) {
        // La lógica de quién puede crear a quién ya está en @PreAuthorize.
        // S1-02: SUPERADMIN nunca se asigna por API (ni siquiera otro SUPERADMIN); solo por script (SEC-05).
        if (req.role() == null || req.role() == UserRole.SUPERADMIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid role");
        }
        return service.create(authentication, req);
    }

    @GetMapping("/users")
    // S1-03 / SEC-03: staff (ADMIN/SUPERVISOR/OPERATIVO) de ESA org, o SUPERADMIN.
    // Si orgId falta, el método responde 400 a quien no sea SUPERADMIN.
    @PreAuthorize("""
    @jwtAuth.isSuperadmin(authentication) or #orgId == null or
    @jwtAuth.hasRoleInOrg(authentication, #orgId, {'ADMINISTRADOR','SUPERVISOR','OPERATIVO'})
""")
    public List<UserSummary> list(@RequestParam(required = false) String orgId,
                                  @RequestParam(required = false) String role,
                                  @RequestParam(required = false) String status,
                                  @RequestParam(required = false) String q,
                                  Authentication authentication) {
        boolean superadmin = jwtAuth.isSuperadmin(authentication);
        if (!superadmin && (orgId == null || orgId.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "orgId is required");
        }
        return supervisorScope.filter(authentication, orgId, service.list(orgId, role, status, q, !superadmin));
    }

    @GetMapping("/users/{id}")
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canViewUser(authentication, #id)")
    public UserSummary get(@PathVariable String id, Authentication authentication) {
        supervisorScope.checkCanView(authentication, id);
        return service.get(id);
    }

    @PutMapping("/users/{id}")
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canManageUser(authentication, #id)")
    public UserSummary update(@PathVariable String id, @RequestBody UpdateUserRequest req,
                              Authentication authentication) {
        supervisorScope.checkCanView(authentication, id); // ARQ-39c-b: tampoco editar condóminos ajenos
        return service.update(authentication, id, req);
    }

    @RequestMapping(value = "/users/{id}/orgs/{orgId}/role", method = {RequestMethod.PUT, RequestMethod.PATCH})
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canChangeRole(authentication, #id, #orgId, #req.role())")
    public UserSummary changeRole(@PathVariable String id, @PathVariable String orgId,
                                  @RequestBody ChangeRoleRequest req, Authentication authentication) {
        supervisorScope.checkCanView(authentication, id); // ARQ-39c-b
        // Validate allowed roles. S1-02: SUPERADMIN ya no es asignable por API.
        if (!"ADMINISTRADOR".equals(req.role())
                && !"SUPERVISOR".equals(req.role()) && !"OPERATIVO".equals(req.role())
                && !"CONDOMINO".equals(req.role())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "invalid role");
        }
        return service.changeRole(id, orgId, req.role());
    }


    @PatchMapping(value = "/users/{id}/orgs/{orgId}/status")
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canManageInOrg(authentication, #id, #orgId)")
    public UserSummary changeStatus(@PathVariable String id,
                                    @PathVariable String orgId,
                                    @RequestBody ChangeStatusRequest req,
                                    Authentication auth) {
        supervisorScope.checkCanView(auth, id); // ARQ-39c-b
        return service.changeStatus(id, orgId, req.status());
    }

    @DeleteMapping("/users/{id}")
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canManageUser(authentication, #id)")
    public  ResponseEntity<Void> delete(@PathVariable String id, Authentication authentication) {
        supervisorScope.checkCanView(authentication, id); // ARQ-39c-b
        service.delete(authentication, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * S12-03: reenviar la invitación (enlace nuevo de 72 h; invalida el anterior). Mismos permisos que administrar a la
     * persona (ADMINISTRADOR; SUPERVISOR solo con condóminos de sus condominios y operativos). 202 · 409 ya activó ·
     * 429 · 502 si el correo no salió.
     */
    @PostMapping("/users/{id}/invite")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication) or @jwtAuth.canManageUser(authentication, #id)")
    public InviteOutcome invite(@PathVariable String id, @RequestBody(required = false) InviteRequest body,
                                Authentication authentication) {
        supervisorScope.checkCanView(authentication, id); // ARQ-39c-b: ni condóminos ajenos
        return service.invite(authentication, id, body);
    }

    @PatchMapping("/users/{id}/org")
    @PreAuthorize("@jwtAuth.isSuperadmin(authentication)")
    public UserSummary changeOrg(@PathVariable String id, @RequestBody ChangeOrgRequest req) {
        return service.changeOrg(id, req.orgId());
    }


}