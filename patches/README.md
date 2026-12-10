# Nicotine+ patches

The current pinned core needs no patches. If a downstream change becomes necessary, add a numbered unified diff such as `0001-description.patch`, with paths relative to the generated Python source root (for example, `a/pynicotine/downloads.py`). The Gradle `preparePythonCore` task applies patches in filename order to its generated copy using `patch -p1`; it never modifies the submodule.
