package com.docukore.cabinet.prescription;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Verifies that the save boundary checks ownership again after loading the design. */
class PrescriptionDesignServiceTest
{
    /** Minimal valid paper layout. */
    private static final byte[] LAYOUT = """
        {"elements":[],"dateSlot":{"y":46,"style":{"font":"sans","size":11,"align":"center","spacing":1}},
         "bodyStyle":{"font":"sans","size":12,"align":"left","spacing":1}}
        """.getBytes(StandardCharsets.UTF_8);

    @Test
    @SuppressWarnings("unchecked")
    void doesNotWriteWhenOwnershipIsNoLongerActiveAfterReadingTheLayout()
    {
        UUID doctor = UUID.randomUUID();
        UUID cabinet = UUID.randomUUID();
        var current = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        var access = mock(AuthorizedCabinetAccess.class);
        var repository = mock(PrescriptionDesignRepository.class);
        var transactions = mock(PlatformTransactionManager.class);
        when(current.requireProfile()).thenReturn(new CurrentAccount.Profile(doctor, null));
        when(authorization.requireSoleAvailableCabinet(doctor)).thenReturn(cabinet);
        when(authorization.isOwner(cabinet, doctor)).thenReturn(true);
        when(access.execute(eq(cabinet), any(Supplier.class)))
            .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var service = new PrescriptionDesignService(current, authorization, access, repository,
            new TransactionTemplate(transactions), new TransactionTemplate(transactions));

        String token = service.getDesign().token();
        var body = new ByteArrayInputStream(LAYOUT)
        {
            @Override
            public byte[] readNBytes(int length)
            {
                when(authorization.isOwner(cabinet, doctor)).thenReturn(false);
                return LAYOUT.clone();
            }
        };
        assertThrows(AccessDeniedException.class, () -> service.saveDesign(body, token));
        verify(repository, never()).save(any(), any());
    }
}
