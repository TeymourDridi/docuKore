package com.docukore.cabinet.patient;

/** PostgreSQL fragments shared by patient listing and detail queries. */
final class PatientQueryFragments
{
    private PatientQueryFragments()
    {
    }

    /**
     * Matches current patient phone contacts for one table alias.
     *
     * @param alias the fixed SQL table alias
     * @return the current PHONE/MOBILE condition
     */
    static String currentPhoneContact(String alias)
    {
        return alias + ".contact_type IN ('PHONE', 'MOBILE') AND " + alias + ".is_current = true";
    }

    /**
     * Defines the deterministic preference order for choosing one current phone contact.
     *
     * @param alias the fixed SQL table alias
     * @return the ordering list without the ORDER BY keyword
     */
    static String preferredContactOrder(String alias)
    {
        return alias + ".is_primary_for_type DESC NULLS LAST, "
            + "CASE WHEN " + alias + ".contact_type = 'PHONE' THEN 0 ELSE 1 END, "
            + alias + ".created_at DESC, " + alias + ".id DESC";
    }

    /**
     * Projects the complete persisted birth date and null for every partial precision.
     *
     * @param alias the fixed SQL table alias
     * @return the birth-date CASE expression
     */
    static String completeBirthDate(String alias)
    {
        return "CASE WHEN " + alias + ".birth_precision = 'COMPLETE_DATE' "
            + "THEN make_date(" + alias + ".birth_year, " + alias + ".birth_month, " + alias + ".birth_day) "
            + "ELSE NULL END";
    }
}
