# Code projects (desktop)

The chooser beside Work speed in Settings controls document meaning and project
walking. Android is not part of this change.

- **Documents only**, the default for new and old settings files, keeps the existing
  content classifier. Documents written by people get meaning vectors; code, logs
  and generated dumps keep their words without vectors.
- **Everything** bypasses the content classifier for every readable document.
  The shared `MeaningBudget.CHUNKS` ceiling still applies. This setting does not
  override hidden, dependency, build, cache, lock-file or manually skipped paths.
- **Skip** does not enter a project or any folder under it, including a chosen
  folder inside a project. A project is identified only by a `.git` directory.
  A `.git` file, `.gitignore`, or another build marker does not identify a project.
  Documents outside projects retain the default content classifier.

Changing to Skip removes already-indexed files from those projects, including
pictures and recordings. Returning to a reading mode discovers them again.
Changing whether Everything is selected invalidates document segments and queues
documents for a fresh read, like the desktop model-change path, without changing
picture or recording vectors. The applied mode is recorded transactionally in the
index so a setting saved before shutdown still reconciles at the next start.

Per-directory watchers stop at project roots. A root-only registration observes
the `.git` marker being added or removed without watching the project's children;
native tree backends filter project events. A chosen subfolder whose project
marker is above it uses polling without walking that project while it is skipped.

New strings are English only. The existing language tests explicitly allow
missing translated keys and verify fallback to English.
