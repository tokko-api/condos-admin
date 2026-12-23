package com.condos.board.service;

import com.condos.board.model.Unit;
import com.condos.board.model.UnitStatus;
import com.condos.board.repository.UnitRepository;
import com.condos.board.users.UserNamesClient;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UnitServiceImpl implements UnitService {

    static final String FULL_MSG = "Esta unidad ya tiene " + Unit.MAX_RESIDENTS + " personas con acceso. Quita a alguien para agregar a otra.";
    static final String DUP_MSG = "Esa persona ya tiene acceso a esta unidad.";
    static final String NOT_CONDOMINO_MSG = "La cuenta debe ser de un condómino de esta organización.";

    private final UnitRepository repo;
    private final MongoTemplate mongo;
    private final UserNamesClient users;

    @Override
    public Unit create(String orgId, String boardId, String identifier, String ownerName,
                        String residentUserId, BigDecimal coefficient, boolean committeeMember) {
        String resident = StringUtils.hasText(residentUserId) ? residentUserId.trim() : null;
        if (resident != null) requireCondomino(orgId, resident); // S10-03: también en el alta (campo deprecado)
        Unit u = Unit.newUnit(orgId, boardId, identifier, ownerName, resident, coefficient, committeeMember);
        try {
            return repo.save(u);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Ya existe una unidad con el identificador '" + identifier + "' en esta colonia");
        }
    }

    @Override
    public Optional<Unit> get(String id) {
        return repo.findById(id);
    }

    @Override
    public List<Unit> listMine(String residentUserId) {
        return repo.findByResidentUserId(residentUserId);
    }

    /**
     * S10-03: solo {@code $set} de los campos que cambian (antes {@code save} del documento completo, que podía pisar la
     * lista de personas con acceso de una operación concurrente). {@code residentUserId} (deprecado) se interpreta como
     * "dar acceso a esta persona" si aún no lo tiene (mismas reglas que {@link #addResident}); nunca quita a nadie.
     */
    @Override
    public Unit update(String id, String identifier, String ownerName, String residentUserId, BigDecimal coefficient,
                        Boolean committeeMember) {
        Unit u = repo.findById(id).orElseThrow(() -> notFound(id));
        Update upd = new Update().set("updatedAt", Instant.now());
        if (StringUtils.hasText(identifier)) upd.set("identifier", identifier);
        if (ownerName != null) upd.set("ownerName", ownerName);
        if (coefficient != null) upd.set("coefficient", coefficient);
        if (committeeMember != null) upd.set("committeeMember", committeeMember);
        try {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(u.getId())), upd, Unit.class);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Ya existe una unidad con el identificador '" + identifier + "' en esta colonia");
        }
        if (StringUtils.hasText(residentUserId) && !u.hasResident(residentUserId.trim())) {
            return addResident(id, residentUserId.trim());
        }
        return repo.findById(id).orElseThrow(() -> notFound(id));
    }

    @Override
    public Unit changeStatus(String id, UnitStatus status) {
        Unit u = repo.findById(id).orElseThrow(() -> notFound(id));
        mongo.updateFirst(Query.query(Criteria.where("_id").is(u.getId())),
                new Update().set("status", status).set("updatedAt", Instant.now()), Unit.class);
        return repo.findById(id).orElseThrow(() -> notFound(id));
    }

    /**
     * S10-03 (ARQ-68): atómico en Mongo (un solo {@code findOneAndUpdate} con la condición "menos de 4 y no la tiene"),
     * así dos altas en paralelo nunca dejan 5. La cuenta debe ser CONDOMINO de la org de la unidad (user-api; 503 si no
     * responde). Mantiene {@code residentUserId} como espejo del primero.
     */
    @Override
    public Unit addResident(String unitId, String userId) {
        Unit u = repo.findById(unitId).orElseThrow(() -> notFound(unitId));
        String uid = userId == null ? null : userId.trim();
        if (!StringUtils.hasText(uid) || uid.length() > 64) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Indica la cuenta a la que quieres dar acceso.");
        }
        if (u.hasResident(uid)) throw new ResponseStatusException(HttpStatus.CONFLICT, DUP_MSG);
        if (u.residents().size() >= Unit.MAX_RESIDENTS) throw new ResponseStatusException(HttpStatus.CONFLICT, FULL_MSG);
        requireCondomino(u.getOrgId(), uid);

        Document current = currentList();
        Document filter = new Document("_id", idOf(unitId)).append("$expr", new Document("$and", List.of(
                new Document("$lt", List.of(new Document("$size", current), Unit.MAX_RESIDENTS)),
                new Document("$not", List.of(new Document("$in", List.of(lit(uid), current)))))));
        List<Document> pipeline = List.of(
                new Document("$set", new Document("residentUserIds", new Document("$concatArrays", List.of(current, lit(List.of(uid)))))
                        .append("updatedAt", new Date())),
                mirrorStage());
        Document after = mongo.getCollection(mongo.getCollectionName(Unit.class))
                .findOneAndUpdate(filter, pipeline, new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (after == null) {
            // perdió la carrera con otra operación: se informa el motivo actual
            Unit now = repo.findById(unitId).orElseThrow(() -> notFound(unitId));
            throw new ResponseStatusException(HttpStatus.CONFLICT, now.hasResident(uid) ? DUP_MSG : FULL_MSG);
        }
        log.info("Acceso a unidad: unidad={} persona={} agregada", unitId, uid);
        return repo.findById(unitId).orElseThrow(() -> notFound(unitId));
    }

    @Override
    public Unit removeResident(String unitId, String userId) {
        repo.findById(unitId).orElseThrow(() -> notFound(unitId));
        Document current = currentList();
        Document filter = new Document("_id", idOf(unitId))
                .append("$expr", new Document("$in", List.of(lit(userId == null ? "" : userId), current)));
        List<Document> pipeline = List.of(
                new Document("$set", new Document("residentUserIds", new Document("$filter", new Document("input", current)
                        .append("as", "r").append("cond", new Document("$ne", List.of("$$r", lit(userId == null ? "" : userId))))))
                        .append("updatedAt", new Date())),
                mirrorStage());
        Document after = mongo.getCollection(mongo.getCollectionName(Unit.class))
                .findOneAndUpdate(filter, pipeline, new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (after == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Esa persona no tiene acceso a esta unidad.");
        }
        log.info("Acceso a unidad: unidad={} persona={} retirada", unitId, userId);
        return repo.findById(unitId).orElseThrow(() -> notFound(unitId));
    }

    /** Lista efectiva: {@code residentUserIds}, o [residentUserId] si el documento aún no está migrado, o []. */
    static Document currentList() {
        return new Document("$ifNull", List.of("$residentUserIds",
                new Document("$cond", List.of(new Document("$gt", Arrays.asList("$residentUserId", null)),
                        List.of("$residentUserId"), List.of()))));
    }

    /** {@code residentUserId} (deprecado) = primero de la lista, o null. */
    static Document mirrorStage() {
        return new Document("$set", new Document("residentUserId",
                new Document("$ifNull", Arrays.asList(new Document("$arrayElemAt", List.of("$residentUserIds", 0)), null))));
    }

    /** Valor literal en una expresión de agregación (un id nunca se interpreta como ruta de campo "$..."). */
    private static Document lit(Object v) {
        return new Document("$literal", v);
    }

    private static Object idOf(String id) {
        return ObjectId.isValid(id) ? new ObjectId(id) : id;
    }

    private void requireCondomino(String orgId, String userId) {
        if (!users.isCondominoOf(orgId, userId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, NOT_CONDOMINO_MSG);
        }
    }

    @Override
    public Page<Unit> list(String boardId, String q, boolean includeInactive,
                            int page, int size, String sortBy, Sort.Direction dir) {
        var pageable = PageRequest.of(page, size, Sort.by(dir, defaultSort(sortBy)));
        boolean hasQuery = StringUtils.hasText(q);
        String regex = hasQuery ? ".*" + q + ".*" : null;

        if (includeInactive) {
            return hasQuery
                    ? repo.findByBoardIdAndIdentifierRegexIgnoreCase(boardId, regex, pageable)
                    : repo.findByBoardId(boardId, pageable);
        }
        return hasQuery
                ? repo.findByBoardIdAndStatusAndIdentifierRegexIgnoreCase(boardId, UnitStatus.ACTIVE, regex, pageable)
                : repo.findByBoardIdAndStatus(boardId, UnitStatus.ACTIVE, pageable);
    }

    private String defaultSort(String sortBy) {
        return (sortBy == null || sortBy.isBlank()) ? "createdAt" : sortBy;
    }

    private ResponseStatusException notFound(String id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "unit not found: " + id);
    }
}
