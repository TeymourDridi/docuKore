package com.docukore.cabinet.prescription;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** Allocates temporary owner-scoped serial batches without storing prescription content. */
@RestController
@RequestMapping("/api/prescriptions/print-jobs")
public class PrescriptionSerialController
{
    /** Authorized serial operations. */
    private final PrescriptionSerialService serials;

    public PrescriptionSerialController(PrescriptionSerialService serials)
    {
        this.serials = serials;
    }

    @PostMapping(value = "/{jobId}/serials", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PrescriptionSerialService.SerialBatch> allocate(@PathVariable String jobId,
        HttpServletRequest request)
    {
        try
        {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(serials.allocate(jobId, request.getInputStream()));
        } catch (IOException ignored)
        {
            throw new PrescriptionLayout.InvalidInput();
        }
    }
}
