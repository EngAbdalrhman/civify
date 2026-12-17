"""Read-only comparison of one R2 bucket and PostgreSQL metadata. No CV downloads."""
import os
from collections import Counter


def compare(rows, objects):
    counts = Counter()
    db_keys = set()
    for key, size, eligible in rows:
        counts["metadata_rows"] += 1
        if key in db_keys:
            counts["duplicate_key_rows"] += 1
        db_keys.add(key)
        if key not in objects:
            counts["missing_object"] += 1
        elif size != objects[key]:
            counts["size_conflict"] += 1
        elif not eligible:
            counts["excluded_by_metadata"] += 1
        else:
            counts["possible_preview_rows"] += 1
    counts["listed_objects"] = len(objects)
    counts["objects_without_active_metadata"] = len(objects.keys() - db_keys)
    return dict(counts)


def main():
    import boto3
    import psycopg

    bucket = os.environ["R2_BUCKET"]
    client = boto3.client("s3", endpoint_url=os.environ["R2_ENDPOINT"], region_name="auto")
    objects = {}
    for page in client.get_paginator("list_objects_v2").paginate(Bucket=bucket):
        for obj in page.get("Contents", []):
            objects[obj["Key"]] = obj["Size"]
    with psycopg.connect(os.environ["TALENT_READONLY_DSN"]) as conn:
        conn.read_only = True
        rows = conn.execute("""
            SELECT f.storage_key,f.file_size,
                   f.user_id>0 AND u.is_email_verified AND u.status='ACTIVE' AND NOT u.is_deleted
                   AND f.file_hash ~ '^[0-9a-f]{64}$' AND f.file_size BETWEEN 1 AND 5242880
                   AND lower(f.file_name) ~ '[.](pdf|docx)$'
            FROM stored_files f LEFT JOIN users u ON u.id=f.user_id
            WHERE NOT f.is_deleted AND f.bucket_name=%s
        """, (bucket,))
        print(compare(rows, objects))


if __name__ == "__main__":
    main()
