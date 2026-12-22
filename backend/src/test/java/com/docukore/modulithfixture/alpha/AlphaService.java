package com.docukore.modulithfixture.alpha;

import com.docukore.modulithfixture.beta.BetaService;

/** Fixture type that legitimately references {@code beta}. */
public final class AlphaService
{
    private final BetaService beta;

    public AlphaService(BetaService beta)
    {
        this.beta = beta;
    }

    public BetaService beta()
    {
        return beta;
    }
}
