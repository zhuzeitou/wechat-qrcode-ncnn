import json
import re
import sys

devices = json.load(sys.stdin)['devices']
candidates = []
for runtime, entries in devices.items():
    match = re.search(r'SimRuntime\.iOS-(\d+(?:-\d+)*)$', runtime)
    if not match:
        continue
    version = tuple(map(int, match[1].split('-')))
    for device in entries:
        if device.get('isAvailable', True) and device['name'].startswith('iPhone'):
            candidates.append((version, device.get('state') == 'Booted', device['udid']))
if not candidates:
    sys.exit(f'No available iPhone simulator: {devices}')
print('SIM_UDID=' + max(candidates)[2])
