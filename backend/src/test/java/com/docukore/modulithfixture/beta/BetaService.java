package com.docukore.modulithfixture.beta;

import com.docukore.modulithfixture.alpha.AlphaService;

/** Fixture type that intentionally introduces both a forbidden dependency and a cycle back to {@code alpha}. */
public final class BetaService
{
    private final AlphaService alpha;

    public BetaService(AlphaService alpha)
    {
        this.alpha = alpha;
    }

    public AlphaService alpha()
    {
        return alpha;
    }
}
