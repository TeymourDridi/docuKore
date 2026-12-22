package com.docukore.cabinet.appointment;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/** Appointment HTTP boundary; authorization, tenant resolution and transactions remain in the service. */
@RestController
@RequestMapping("/api/appointments")
public class AppointmentController
{
    /** Authorized appointment application service. */
    private final AppointmentService appointments;

    /**
     * Construct the appointment HTTP boundary.
     *
     * @param appointments authorized appointment application service
     */
    public AppointmentController(AppointmentService appointments)
    {
        this.appointments = appointments;
    }

    /**
     * Read current agenda setup and permissions.
     *
     * @param servletRequest request used to reject unsupported query parameters
     * @return current agenda timezone and effective permissions
     */
    @GetMapping("/context")
    ResponseEntity<AgendaContextResponse> context(HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        return ok(appointments.context());
    }

    /**
     * Select or correct the cabinet timezone before the first appointment.
     *
     * @param request explicit timezone selection
     * @param servletRequest request used to reject unsupported query parameters
     * @return refreshed agenda context
     */
    @PutMapping("/time-zone")
    ResponseEntity<AgendaContextResponse> setTimeZone(@RequestBody AgendaTimeZoneRequest request,
                                                        HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        return ok(appointments.setTimeZone(request));
    }

    /**
     * Read the requested cabinet civil day.
     *
     * @param date optional yyyy-MM-dd cabinet date
     * @param page zero-based page number
     * @param size bounded page size
     * @param servletRequest request used to reject unsupported query parameters
     * @return agenda page
     */
    @GetMapping
    ResponseEntity<AppointmentPageResponse> day(@RequestParam(required = false) String date,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "50") int size,
                                                 HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest, "date", "page", "size");
        return ok(appointments.day(date, page, size));
    }

    /**
     * Create a scheduled appointment.
     *
     * @param request appointment creation input
     * @param servletRequest request used to reject unsupported query parameters
     * @return created appointment and its resource location
     */
    @PostMapping
    ResponseEntity<AppointmentResponse> create(@RequestBody CreateAppointmentRequest request,
                                                HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        AppointmentResponse response = appointments.create(request);
        return ResponseEntity.created(URI.create("/api/appointments/" + response.id()))
            .cacheControl(CacheControl.noStore())
            .body(response);
    }

    /**
     * Read one tenant-scoped appointment.
     *
     * @param id appointment identifier
     * @param servletRequest request used to reject unsupported query parameters
     * @return appointment detail
     */
    @GetMapping("/{id}")
    ResponseEntity<AppointmentResponse> get(@PathVariable String id, HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        return ok(appointments.get(AppointmentInput.uuid(id)));
    }

    /**
     * Apply a presence-aware schedule or detail patch.
     *
     * @param id appointment identifier
     * @param request appointment patch
     * @param servletRequest request used to reject unsupported query parameters
     * @return authoritative appointment detail
     */
    @PatchMapping("/{id}")
    ResponseEntity<AppointmentResponse> update(@PathVariable String id,
                                                @RequestBody UpdateAppointmentRequest request,
                                                HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        return ok(appointments.update(AppointmentInput.uuid(id), request));
    }

    /**
     * Apply a versioned lifecycle status transition.
     *
     * @param id appointment identifier
     * @param request status transition command
     * @param servletRequest request used to reject unsupported query parameters
     * @return authoritative appointment detail
     */
    @PatchMapping("/{id}/status")
    ResponseEntity<AppointmentResponse> status(@PathVariable String id,
                                                @RequestBody UpdateAppointmentStatusRequest request,
                                                HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest);
        return ok(appointments.status(AppointmentInput.uuid(id), request));
    }

    /**
     * Read immutable appointment lifecycle history.
     *
     * @param id appointment identifier
     * @param page zero-based page number
     * @param size bounded page size
     * @param servletRequest request used to reject unsupported query parameters
     * @return history page
     */
    @GetMapping("/{id}/history")
    ResponseEntity<AppointmentHistoryResponse> history(@PathVariable String id,
                                                        @RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(defaultValue = "20") int size,
                                                        HttpServletRequest servletRequest)
    {
        requireOnlyQueryParameters(servletRequest, "page", "size");
        return ok(appointments.history(AppointmentInput.uuid(id), page, size));
    }

    private static void requireOnlyQueryParameters(HttpServletRequest request, String... allowed)
    {
        var accepted = java.util.Set.of(allowed);
        var names = request.getParameterNames();
        while (names.hasMoreElements())
        {
            if (!accepted.contains(names.nextElement()))
            {
                throw new AppointmentService.InvalidInput();
            }
        }
    }

    private static <T> ResponseEntity<T> ok(T body)
    {
        return ResponseEntity.status(HttpStatus.OK).cacheControl(CacheControl.noStore()).body(body);
    }
}
