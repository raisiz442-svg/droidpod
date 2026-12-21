## Input migration

Use `tools/list` for exact option types and limits. Omit unused keys, including nested ones. For a call without options, omit `arguments` or send `{}`. Sending `"arguments":null` fails. Replace `{"name":"sync","timeout_ms":null}` with `{"name":"sync"}` for a saved script without a deadline. A positive integer sets a deadline. Only waits and app launches accept a zero timeout for an immediate check. Null is valid inside the script's `args` object. Keep meaningful values such as `index:0`, `return_tree:false` and `text:""` to clear a field.

Send only keys for the selected mode. For a single downward scroll use `{}` and leave out `max_scrolls` and `exact`. Use one `#` prefix for a resource ID, as in `within:"#list"`. A second `#` belongs to the ID. Blank selectors, including strings made only of invisible spaces or U+0085, fail.

In scripts, use plain options such as `scroll({direction:"up"})`. If a target or stop condition is `undefined`, stop and check the source of the value. Removing that condition could select a different control. On `invalid_args`, check for earlier inputs before retrying. See **Options and migration** in `droidpod://script-api`.
