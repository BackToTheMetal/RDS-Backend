ALTER TABLE mpslab.commit_blocks
    DROP CONSTRAINT commit_blocks_repo_id_root_id_block_id_fkey;

DROP TABLE mpslab.rec_block_anchors;
DROP TABLE mpslab.block_anchors;
