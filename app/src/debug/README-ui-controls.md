# Debug UI controls

The primary entry point is the explicit `DebugUiCommandReceiver`: each ordered
broadcast inspects or operates the **already-running MainActivity** in its current
process/session. A private startup-only `DebugUiInitializer` registers one weak
Activity registry. Neither launches, finishes, focuses or restarts an Activity,
forwards commands to a recorder Service, changes permission, or schedules polling.
Cold process queries return `NO_ACTIVITY` until the app is launched normally.

Implementation and manifest entry live only in `src/debug`; tests live only in
`src/testDebug`. Normal `release` has none of these sources or manifest declarations.
The receiver reads the page presented by MainActivity and invokes its native action dispatcher.

## Installation and usage

Use an isolated debug installation with a distinct application ID. Do not install
ordinary `assembleDebug` over an installation containing recordings you want to
preserve: the standard debug variant shares the normal application's ID. These
controls do **not** configure or install a suffixed debug artifact. The separate
opt-in reliability runner retains its existing suffixed-package restriction.

After provisioning the isolated debug installation, take a snapshot using an
explicit ordered shell broadcast (the sender needs `DUMP`):

```sh
adb shell am broadcast --receiver-foreground \
  -n '<installed-debug-package>/app.smallthingz.reverb.DebugUiCommandReceiver' \
  -a app.smallthingz.reverb.debug.ui.SNAPSHOT
```

Read the returned JSON's `generation`, then send one typed activation:

```sh
adb shell am broadcast --receiver-foreground \
  -n '<installed-debug-package>/app.smallthingz.reverb.DebugUiCommandReceiver' \
  -a app.smallthingz.reverb.debug.ui.ACTIVATE \
  --es control_id navigation.settings --es generation '<exact-snapshot-generation>'
```

The ordered broadcast returns bounded JSON. The receiver ignores unordered broadcasts. There is no intent filter, network listener, general evaluator,
provider query/mutation API, or Service forwarding. Snapshot takes no extras;
ACTIVATE takes exactly the two string extras above. Unknown verbs/IDs/extra fields
return `INVALID_REQUEST` without invoking UI handlers. The process UUID invalidates
prior tokens after restart. Re-query after a frame/state transition rather than
retrying a stale token. The receiver returns immediately with the current state;
it has no await loop, executor, posted action, or focus promotion.

`DISPATCHED` means the native dispatcher accepted the invocation. Query again to observe rendering/hydration/scrolling.
A blocked query still reports its state. Onboarding, absent Main UI, dialogs that
own focus, lifecycle pause and ordinary permission gates stay in place.

## Stable IDs and results

| ID | Real action |
| --- | --- |
| `navigation.settings` | Presented Settings action |
| `navigation.incidents` | Currently admitted Incidents action |
| `navigation.library` | Currently admitted Files/Library action |
| `navigation.back` | Presented Back action |
| `library.scroll.forward` | Forward scroll when exposed by Library |
| `library.scroll.backward` | Backward scroll when exposed by Library |
| `incidents.selection.enter` | Incidents' real Multi-select action |
| `incidents.selection.all` | Incidents' real Select all action (never Deselect all) |

For button actions the receiver matches exact IDs on the currently presented native page. An ID must
identify a single enabled button. Incidents Select all additionally requires the
current localized Select all label because its native button also handles Deselect
all. Scroll commands use the visible Library viewport’s advertised accessibility
actions. A direction becomes unavailable at its boundary. Only the eight listed protocol IDs are accepted.

Snapshots return the presented page title in `pageTitle`. The selection controls
indicate whether Incidents selection mode is active when that state is observable.
The legacy `navigation` flags report the presented route. `libraryScrollOffset`
reports the observed viewport offset in pixels when available.

Generation tokens bind the process, Activity lifecycle, presented page instance
and observed availability. Snapshot and activation run synchronously on the main
thread. A paused, detached, hidden, unfocused or pending-layout window cannot
dispatch. After navigation, query again once the next page has been presented.
Pages over 4096 items return `TREE_LIMIT` before control discovery.

## Optional batch instrumentation

`DebugUiInstrumentation` is a separate scripted driver. Unlike the primary receiver,
it starts an instrumented process, launches MainActivity and finishes at plan end.
Use it for a new instrumented session. The separate `ReliabilityInstrumentation`
retains its own suffixed-package check. Configure the isolated debug target described
above before using this batch driver; it is declared only in the debug manifest.
It accepts up to 16 comma-separated `snapshot`, `activate:<id>`, `await:<id>` commands
(1024 characters). Await polls on the instrumentation worker with a 3-second polling
budget, capped by a 30-second plan budget that begins after startup. Deadlines are
checked between synchronous UI observations. Startup and waiting for main-thread
execution can extend elapsed time beyond those budgets. Results are JSON in
`ui_result` and final `ui_results`.

Complete native onboarding and respond to any platform permission prompts through
normal UI before running an unattended activation plan. The commands neither answer
nor bypass those prompts. MainActivity must be resumed and focused, its layout
settled, and the requested control `READY`. Startup alone does not establish these
conditions. If a prompt or lifecycle transition interrupts the plan, restore the
normal UI prerequisites and rerun it. An incomplete plan or `NOT_RESUMED` result is
not a successful activation. Inspect each command's JSON: a snapshot-only plan can
finish successfully while reporting an unavailable UI, and `DISPATCHED` only means
the activation handler accepted the action.

```sh
adb shell am instrument -w \
  -e plan 'snapshot,await:navigation.settings,activate:navigation.settings,snapshot' \
  '<installed-debug-package>/app.smallthingz.reverb.DebugUiInstrumentation'
```

## Tests

Run the host suites on `testDebugUnitTest` (package `app.smallthingz.reverb`):
`DebugUiControlsTest`, `DebugUiActivitiesTest`, `DebugUiCommandReceiverTransportTest`, `DebugUiBoundsTest`
and `DebugUiInstrumentationArgumentsTest`. They cover page admission, read-only inspection, stale tokens, dispatch,
select-all direction, the native item budget, ordered receiver results and
instrumentation arguments.

Release source exclusion is structural. Verify that the built release APK contains
no `DebugUi*` classes or their manifest declarations before making artifact-content or
size claims.
