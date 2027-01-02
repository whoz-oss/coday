package io.whozoss.agentos.sdk.run

/**
 * Why a run started, so that code deciding what a run may do can tell a run a person is driving from one nobody is
 * watching.
 *
 * Other values may be added: a `when` over it should keep an `else` branch.
 */
enum class RunOrigin {
    /** A person posted the message that started the run (or the answer that resumed it). The default. */
    INTERACTIVE,

    /** A scheduled prompt started the run: the user it acts for is its target, not someone at the keyboard. */
    SCHEDULED,
}
