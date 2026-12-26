// WP-106: people's work on human tasks (docs/human-tasks.md). Before it asks this policy, the runtime has refused
// everyone who is not a person, is from another tenant, lacks the scope of the exact action, decides a task they do not
// hold, or must stay away from the task as its initiator. It has also refused every closed or overdue task. A rule here can
// only narrow that further. These are the reference rules bundled with the runtime; a deployment can name another
// folder (agentic.human.policy-folder).
//
// Scopes: human-task:decide records a decision, human-task:route claims, assigns, delegates, reassigns and escalates,
// human-task:cancel withdraws. The names wait for the product owner's approval.

@id("human-tasks.act")
permit (principal is User, action == Action::"human_task_action", resource)
when {
  context.scopes.contains("human-task:decide") ||
  context.scopes.contains("human-task:route") ||
  context.scopes.contains("human-task:cancel")
};

// Whoever may act has to be able to read. Which tasks they see is decided by the service.
@id("human-tasks.read")
permit (principal is User, action == Action::"data_access", resource == Resource::"human-tasks.read")
when {
  context.scopes.contains("human-task:decide") ||
  context.scopes.contains("human-task:route") ||
  context.scopes.contains("human-task:cancel")
};
