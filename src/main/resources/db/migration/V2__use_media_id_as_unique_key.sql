ALTER TABLE public.reels
    ADD COLUMN media_id varchar(255);

UPDATE public.reels
SET media_id = COALESCE(
    NULLIF(BTRIM(metadata ->> 'pk'), ''),
    NULLIF(split_part(regexp_replace(BTRIM(metadata ->> 'id'), '^POLARIS_', ''), '_', 1), ''),
    NULLIF(BTRIM(metadata ->> 'id'), ''),
    reel_id
);

DELETE FROM public.reels a
USING (
    SELECT ctid,
           ROW_NUMBER() OVER (
               PARTITION BY media_id
               ORDER BY (video_url IS NOT NULL) DESC, id ASC, ctid ASC
           ) AS rn
    FROM public.reels
) b
WHERE a.ctid = b.ctid AND b.rn > 1;

ALTER TABLE public.reels
    ALTER COLUMN media_id SET NOT NULL;

ALTER TABLE public.reels
    DROP CONSTRAINT IF EXISTS reels_reel_id_unique;

DROP INDEX IF EXISTS reels_reel_id_unique;

ALTER TABLE public.reels
    ADD CONSTRAINT reels_media_id_unique UNIQUE (media_id);

CREATE INDEX IF NOT EXISTS idx_reels_reel_id
    ON public.reels (reel_id);
