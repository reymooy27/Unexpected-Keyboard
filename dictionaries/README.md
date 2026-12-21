# Indonesian dictionary (`id`)

`id.dict` is built from:

- `Helium314/aosp-dictionaries` `main_id__experimental.combined` (GPL-3.0)
- `hermitdave/FrequencyWords` Indonesian 2018 frequency list (content CC BY-SA 4.0)
- Curated software engineering terms (Git, Docker, Claude, API, frontend/backend, cloud, DevOps, etc.)

Build command (cdict-tool from `Julow/cdict`):

```
cdict-tool build --subst-file=substitutions.json -o id.dict main:id_merged.combined
gzip -9 -n -c id.dict > id.dict
```

Checksum in `res/values/dictionaries.xml` is SHA-256 of the decompressed dictionary data.
