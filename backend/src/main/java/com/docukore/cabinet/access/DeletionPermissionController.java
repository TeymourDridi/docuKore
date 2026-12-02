package com.docukore.cabinet.access;

import com.docukore.cabinet.access.CabinetAuthorizationService.DeletionCapabilities;
import com.docukore.cabinet.membership.MembershipPermissionRepository.DeletionTarget;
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

/** Current cabinet deletion capabilities and owner-controlled delegation. */
@RestController
@RequestMapping("/api/cabinet")
public class DeletionPermissionController
{
    /** Resolves the tenant and enforces capability and management permissions. */
    private final DeletionPermissionService deletionPermissions;

    public DeletionPermissionController(DeletionPermissionService deletionPermissions)
    {
        this.deletionPermissions = deletionPermissions;
    }

    @GetMapping("/deletion-capabilities")
    ResponseEntity<DeletionCapabilities> capabilities()
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(deletionPermissions.capabilities());
    }

    @GetMapping("/deletion-permissions")
    ResponseEntity<List<DeletionTarget>> list()
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(deletionPermissions.list());
    }

    @PutMapping("/deletion-permissions/{membershipId}")
    ResponseEntity<Void> setGrant(@PathVariable UUID membershipId, @RequestBody UpdatePermissionGrant request)
    {
        deletionPermissions.setGrant(membershipId, request.granted());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
