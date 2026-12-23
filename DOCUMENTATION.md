# Documentation guidelines

Write for someone using the code in this checkout. Update the relevant guide in the
same change as the behavior. Replace obsolete instructions in place.

## Decide what belongs

- **Current behavior** belongs in the guide for that task. Give the prerequisite,
  action, expected result and a recovery step when failure is likely.
- **Change history** belongs in Git and pull requests. Put release highlights and
  version-specific upgrade notices in [GitHub Releases](https://github.com/HyunSeob/droidpod/releases).
  Omit shipped-feature lists, fixed-issue timelines and PR numbers from guides.
- **Compatibility** belongs where it affects a decision. Keep Android requirements,
  permission differences, active workarounds and data preserved on upgrade.
  Distinguish project testing from user reports. Link an open issue when it helps
  diagnose a current problem.
- **Migration** belongs in [the migration guide](docs/migration.md) when a caller must
  change something. Show the symptom, corrected call, effect and safe retry conditions.
  Keep warnings about data loss, permissions or exposure at the point of action.

For example, a new optional argument needs a current example in the tool reference.
If an existing call stops working, also show how to correct it. The release notes
can say which version introduced the change.

## Choose one home for each explanation

Start at the [documentation index](README.md#documentation). Link to the detailed
explanation from other pages. A short warning or summary can stand on its own.

| Reader or task | Where to edit |
| --- | --- |
| First visit | [README](README.md) for purpose, quick start, risks and navigation |
| Phone owner | [Setup](docs/setup.md), [Take Control](docs/take-control.md) or [troubleshooting](docs/troubleshooting.md) |
| Permissions and data handling | [Security model](docs/security.md) for protections and limits, [security policy](SECURITY.md) for support and reporting |
| MCP caller | [Tools](docs/tools.md) for the API, [scripts](docs/scripts.md) for workflows and approvals, [webhook](docs/webhook.md) for deliveries |
| Agent | [Pairing](docs/agent-setup.md) before connection, [skill](SKILL.md) for routine operation, [script API](tsfunnel/guides/script-api.md) for function signatures |
| Contributor | [Development](docs/development.md) for engineering and releases, [AGENTS.md](AGENTS.md) for repository instructions |
| Product and UI decisions | [Product](PRODUCT.md) for users and goals, [design](DESIGN.md) for visual and interaction rules |

## Keep facts verifiable

- Link to the [latest release](https://github.com/HyunSeob/droidpod/releases/latest)
  for downloads. Use placeholders such as `DroidPod/<version>` in examples.
  Use `tools/list` for available tools. Avoid hand-maintained release numbers,
  tool counts and language lists in prose.
- Use exact UI labels, tool names, scopes and error codes. Use fictional data and
  placeholders for private hostnames, credentials, notifications and device IDs.
- Write documentation in English. Follow [translation guidance](TRANSLATING.md)
  for app, browser and website copy. Keep HTML fallback text consistent with English.
- Use relative links in repository guides. The agent setup guide also runs as a
  standalone file on GitHub Pages, so use full URLs there. When moving a section,
  update incoming links and keep a short pointer at widely shared anchors.

## Review before merging

1. Follow the path from the README to the changed task. Check local files, anchors
   and examples. Search for old names, links and conflicting copies.
2. For MCP changes, follow [API design](docs/development.md#mcp-api-design) and
   check examples against the [contract](contract/README.md). Keep the body of
   `SKILL.md` identical to [guide.md](tsfunnel/guides/guide.md). The server embeds
   the guides under `tsfunnel/guides/` in the app. Keep migration help in the
   [on-demand resource](tsfunnel/guides/migration.md) and out of the installed skill.
3. Run `git diff --check`. For localized copy run `python3 scripts/check-i18n.py`.
   For embedded guides run `(cd tsfunnel && go test ./...)` and review the
   [release choice](docs/development.md#versions-and-releases).
