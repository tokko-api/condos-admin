package com.condos.board.model;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Document(collection = "boards")
public class Board {
    @Id
    public String id;
    public String orgId;
    public String name;
    public String description;

    // Supervisor asignado al condominio/colonia (referencia libre a user-api, sin FK)
    public String supervisorUserId;
    public String supervisorName; // denormalizado para mostrar sin llamar a user-api

    public BoardStatus status = BoardStatus.ACTIVE;
    public Instant createdAt = Instant.now();
    public Instant updatedAt = Instant.now();

    /**
     * S3-04: datos de pago (D8). NO se expone en BoardResponse y PUT/PATCH/alta de board no lo tocan
     * (contra mass assignment); su única ruta de escritura es PUT /boards/{id}/payment-info.
     */
    public PaymentInfo paymentInfo;

}