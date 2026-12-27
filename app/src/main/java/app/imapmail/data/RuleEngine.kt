package app.imapmail.data

object RuleEngine {

    private fun matches(rule: Rule, h: MailHeader): Boolean {
        val needle = rule.text.trim().lowercase()
        if (needle.isEmpty()) return false
        val haystack = when (rule.field) {
            RuleField.FROM -> "${h.from} ${h.fromAddress}"
            RuleField.TO -> h.toAddrs
            RuleField.SUBJECT -> h.subject
        }.lowercase()
        return haystack.contains(needle)
    }

    /**
     * Applies the enabled rules that belong to [repo]'s account to [h], which must be in the Inbox.
     * Returns true when the message no longer needs a notification (it was moved, deleted or marked read).
     */
    suspend fun apply(repo: MailRepository, rules: List<Rule>, h: MailHeader): Boolean {
        var handled = false
        for (rule in rules) {
            if (!rule.enabled) continue
            if (rule.accountId.isNotEmpty() && rule.accountId != repo.account.id) continue
            if (!matches(rule, h)) continue
            when (rule.action) {
                RuleAction.STAR -> repo.setFlagged(h.folder, listOf(h.uid), true)
                RuleAction.MARK_READ -> {
                    repo.setSeen(h.folder, listOf(h.uid), true)
                    handled = true
                }
                RuleAction.MOVE -> {
                    if (rule.target.isNotBlank() && rule.target != h.folder) {
                        repo.move(h.folder, listOf(h.uid), rule.target)
                        return true
                    }
                }
                RuleAction.DELETE -> {
                    repo.delete(h.folder, listOf(h.uid))
                    return true
                }
            }
        }
        return handled
    }
}
