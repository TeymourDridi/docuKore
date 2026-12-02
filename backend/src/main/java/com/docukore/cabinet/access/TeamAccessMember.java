package com.docukore.cabinet.access;

import java.util.UUID;

/**
 * Owner-visible member access and currently available actions.
 *
 * @param membershipId the cabinet membership identifier used for mutations
 * @param memberReference the stable display reference, even for members with the same name
 * @param fullName the display name if available
 * @param role the role in this cabinet
 * @param effectiveAccess the effective clinical Read/Write level
 * @param deletionGranted whether a separate deletion grant is active, even if it is ineffective
 * @param canDeleteRecords whether this member can delete records now
 * @param canGrantReadWrite whether an owner can grant Write to this member now
 * @param canRevokeReadWrite whether an owner can revoke Write from this member now
 * @param canGrantDeletion whether an owner can grant deletion to this member now
 * @param canRevokeDeletion whether an owner can revoke deletion from this member now
 * @param readWriteManagementAvailable whether the Write grant view is ready
 * @param deletionManagementAvailable whether both clinical deletion and the deletion grant view are ready
 */
record TeamAccessMember(UUID membershipId, String memberReference, String fullName, String role,
                        Permission effectiveAccess, boolean deletionGranted, boolean canDeleteRecords,
                        boolean canGrantReadWrite, boolean canRevokeReadWrite, boolean canGrantDeletion,
                        boolean canRevokeDeletion, boolean readWriteManagementAvailable,
                        boolean deletionManagementAvailable)
{
}
