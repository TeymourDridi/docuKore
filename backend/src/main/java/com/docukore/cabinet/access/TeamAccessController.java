package com.docukore.cabinet.access;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Owner-managed roster and Read/Write permissions for the current cabinet. */
@RestController
@RequestMapping("/api/cabinet/team/members")
public class TeamAccessController
{
    /** Resolves the current cabinet and coordinates owner permission changes. */
    private final DeletionPermissionService permissions;

    public TeamAccessController(DeletionPermissionService permissions)
    {
        this.permissions = permissions;
    }

    @GetMapping
    ResponseEntity<List<TeamAccessMember>> members()
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(permissions.listTeamMembers());
    }

    @PutMapping("/{membershipId}/read-write")
    ResponseEntity<Void> setReadWriteGrant(@PathVariable UUID membershipId, @RequestBody UpdatePermissionGrant request)
    {
        permissions.setReadWriteGrant(membershipId, request.granted());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
