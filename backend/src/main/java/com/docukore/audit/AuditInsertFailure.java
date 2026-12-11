package com.docukore.audit;

import org.springframework.dao.DataAccessException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Mandatory audit insert rejected on the enlisted connection; its diagnostic stack is logged at that boundary. */
public final class AuditInsertFailure extends DataAccessException
{
    AuditInsertFailure(String message, Throwable cause)
    {
        super(message, cause);
    }

    /**
     * Identify an already diagnosed insert through a transaction or persistence wrapper.
     * @param failure failure propagated to an operational boundary
     * @return whether the insert boundary already reported the driver stack
     */
    public static boolean isIn(Throwable failure)
    {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause())
        {
            if (current instanceof AuditInsertFailure)
            {
                return true;
            }
        }
        return false;
    }
}
