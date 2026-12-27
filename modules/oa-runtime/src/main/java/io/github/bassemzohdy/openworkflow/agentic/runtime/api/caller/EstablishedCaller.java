package io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller;

import jakarta.enterprise.context.RequestScoped;

/** The caller of the current request, so that its token is verified and its request is counted only once. */
@RequestScoped
class EstablishedCaller {

    private CallerAuthority authority;

    CallerAuthority get() {
        return authority;
    }

    void set(CallerAuthority authority) {
        this.authority = authority;
    }
}
