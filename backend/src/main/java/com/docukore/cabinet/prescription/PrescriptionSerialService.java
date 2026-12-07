package com.docukore.cabinet.prescription;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Authorizes serial allocation using only server-resolved ownership and the persisted layout. */
@Service
public class PrescriptionSerialService
{
    /** Current authenticated account. */
    private final CurrentAccount currentAccount;
    /** Active ownership resolver. */
    private final CabinetAuthorizationService authorization;
    /** Trusted tenant gateway. */
    private final AuthorizedCabinetAccess cabinetAccess;
    /** Persisted reusable layouts. */
    private final PrescriptionDesignRepository designs;
    /** Durable allocation persistence. */
    private final PrescriptionSerialRepository serials;
    /** Explicit write transaction. */
    private final TransactionTemplate writes;

    public PrescriptionSerialService(CurrentAccount currentAccount, CabinetAuthorizationService authorization,
        AuthorizedCabinetAccess cabinetAccess, PrescriptionDesignRepository designs,
        PrescriptionSerialRepository serials,
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.currentAccount = currentAccount;
        this.authorization = authorization;
        this.cabinetAccess = cabinetAccess;
        this.designs = designs;
        this.serials = serials;
        this.writes = new TransactionTemplate(transactionManager);
    }

    SerialBatch allocate(String identifier, InputStream body)
    {
        requireOwner();
        int count = count(PrescriptionLayout.readObject(body));
        UUID job;
        try
        {
            job = UUID.fromString(identifier);
        } catch (IllegalArgumentException ignored)
        {
            throw new PrescriptionLayout.InvalidInput();
        }
        if (!job.toString().equalsIgnoreCase(identifier) || job.version() != 7 || job.variant() != 2)
        {
            throw new PrescriptionLayout.InvalidInput();
        }
        Instant created = Instant.ofEpochMilli(job.getMostSignificantBits() >>> 16);
        Instant now = Instant.now();
        if (created.isAfter(now.plusSeconds(60)))
        {
            throw new PrescriptionLayout.InvalidInput();
        }
        Instant expiry = created.plus(24, ChronoUnit.HOURS);
        if (!expiry.isAfter(now))
        {
            throw new JobExpired();
        }
        Owner owner = requireOwner();
        return cabinetAccess.execute(owner.cabinet(), () -> writes.execute(status ->
        {
            PrescriptionLayout layout = designs.find(owner.account());
            if (layout != null && !layout.hasSerial())
            {
                throw new SerialMissing();
            }
            return new SerialBatch(serials.allocate(owner.account(), job, count, expiry));
        }));
    }

    private Owner requireOwner()
    {
        UUID actor = currentAccount.requireProfile().id();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        if (!authorization.isOwner(cabinet, actor))
        {
            throw new AccessDeniedException("Prescriptions require active cabinet ownership");
        }
        return new Owner(actor, cabinet);
    }

    private static int count(Object value)
    {
        if (value instanceof Map<?, ?> map && map.keySet().equals(Set.of("count"))
            && map.get("count") instanceof Number number)
        {
            try
            {
                int count = new BigDecimal(number.toString()).intValueExact();
                if (count >= 1 && count <= 50)
                {
                    return count;
                }
            } catch (ArithmeticException ignored)
            {
                throw new PrescriptionLayout.InvalidInput();
            }
        }
        throw new PrescriptionLayout.InvalidInput();
    }

    /**
     * Server-resolved authorization scope.
     * @param account owner account
     * @param cabinet trusted cabinet
     */
    private record Owner(UUID account, UUID cabinet)
    {
    }

    /**
     * Ordered immutable serials, one per physical sheet.
     * @param serials grouped numeric serials
     */
    public record SerialBatch(List<String> serials)
    {
    }

    /** Saved layout intentionally contains no serial element. */
    static final class SerialMissing extends RuntimeException
    {
    }

    /** An immutable job cannot be resized. */
    static final class CountChanged extends RuntimeException
    {
    }

    /** Timestamped job has expired and must never allocate again. */
    static final class JobExpired extends RuntimeException
    {
    }
}
