[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Fix rejected MCP calls and scripts

If a call fails with `invalid_args`, check the named option against the phone’s
`tools/list` response. Reconnect if the client caches tool definitions.
If the call was part of a script, check the screen and `phone_status.last_actions`
before retrying. Earlier steps may have run.

## Correct the arguments

Use [the current input rules](tools.md#arguments). For a call without options,
omit `arguments` or send `"arguments":{}`. Keep meaningful values such as
`index:0`, `return_tree:false` and `text:""`.

| Call to check | Corrected arguments | Effect |
| --- | --- | --- |
| `phone_run_script {"name":"sync","timeout_ms":null}` | `{"name":"sync"}` | No script deadline |
| `phone_script {"code":"return args.x","args":null}` | `{"code":"return args.x","args":{"x":null}}` | Pass a null data value. Omit `args` for an empty object |
| `phone_screenshot {"max_width":1600,"crop":null}` | `{"max_width":1080}` | Full screen at the largest supported width |
| `phone_click {"target":{"text":"Next","index":null}}` | `{"target":{"text":"Next"}}` | Require an unambiguous match. Use `index:0` only to select the first match |
| `phone_scroll {"max_scrolls":8}` | `{}` | Scroll down once. Add `until_text` for a search |
| `phone_scripts {"action":"list","name":null}` | `{"action":"list"}` | List saved scripts |
| `phone_read_list {"exact":false}` | `{}` | Use `exact` only with `stop_on_text` |
| `phone_click {"text":"Next","within":"##list"}` | `{"text":"Next","within":"#list"}` | Select inside the ID `list`. A second `#` is part of the ID |

## Check script options

Use visible text for selector labels. U+0085 and other whitespace alone fail
validation. In scripts, replace Maps and typed arrays with plain option
objects. When an intended selector or stop condition is `undefined`, fix the
missing value before retrying. Removing it can change what the step does.

See [script option examples](../tsfunnel/guides/script-api.md#options-and-migration).
From an MCP client, read `droidpod://guide` or `droidpod://script-api` with `resources/read`.
