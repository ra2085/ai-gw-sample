# How to Contribute

We would love to accept your patches and contributions to this project.

## Before You Begin

### Sign our Contributor License Agreement

Contributions to this project must be accompanied by a
[Contributor License Agreement](https://cla.developers.google.com/about) (CLA).
You (or your employer) retain the copyright to your contribution; this simply
gives us permission to use and redistribute your contributions as part of the
project.

If you or your current employer have already signed the Google CLA (even if it
was for a different project), you probably do not need to do it again.

Visit <https://cla.developers.google.com/> to see your current agreements or to
sign a new one.

### Review our Community Guidelines

This project follows [Google's Open Source Community
Guidelines](https://opensource.google/conduct/).

## Contribution Process

### Code Reviews

All submissions, including submissions by project members, require review. We
use [GitHub pull requests](https://docs.github.com/articles/about-pull-requests)
for this purpose.

### Pull Request Checklist

- Include the standard Apache 2.0 license header on every new source, script,
  Java, and YAML file.
- Run `apigee-go-gen render apiproxy` against `templates/ai-gateway/apiproxy.yaml`
  and `templates/ai-gateway/values.quickstart.yaml` to confirm template rendering
  succeeds.
- Run unit tests in `callout/` and `tests/unit/` when modifying Java callouts or
  template logic.
- Build the documentation site with `mkdocs build --strict` when updating `docs/`.
