# Nicotine+ patches

The numbered downstream patches are applied to the Gradle-generated Python source root using `patch -p1`. The submodule remains unchanged.

- `0001-mobile-transfer-identity-and-response-limits.patch` uses structured transfer identifiers, records completed file paths in transfer history, preserves cancelled queue entries, and limits incoming peer response sizes and counts for mobile devices.
- `0002-transfer-cancellation-and-folder-destinations.patch` keeps cancelled transfers out of automatic retry queues and updates the destination of existing unfinished transfers when their folder is requested.
