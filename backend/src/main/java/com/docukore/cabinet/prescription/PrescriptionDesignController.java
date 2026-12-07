package com.docukore.cabinet.prescription;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** Reads or replaces the authenticated doctor's reusable paper design. */
@RestController
@RequestMapping("/api/prescriptions/design")
public class PrescriptionDesignController
{
    /** Binds the draft to the server-resolved scope without changing the layout payload. */
    private static final String EDITOR_CONTEXT = "X-Prescription-Context";
    /** Authorized design operations. */
    private final PrescriptionDesignService designs;

    public PrescriptionDesignController(PrescriptionDesignService designs)
    {
        this.designs = designs;
    }

    @GetMapping
    ResponseEntity<PrescriptionDesignContext> getDesign()
    {
        var context = designs.getDesign();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(EDITOR_CONTEXT, context.token()).body(context.design());
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PrescriptionDesignContext> saveDesign(HttpServletRequest request,
        @RequestHeader(value = EDITOR_CONTEXT, required = false) String context)
    {
        try
        {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(designs.saveDesign(request.getInputStream(), context));
        } catch (IOException ignored)
        {
            throw new PrescriptionLayout.InvalidInput();
        }
    }
}
