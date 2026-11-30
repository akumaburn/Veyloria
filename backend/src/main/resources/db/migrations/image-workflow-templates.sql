-- Built-in ComfyUI workflow templates (phase 1). Standard-node placeholder
-- graphs with per-family dimensions and save prefixes; the builder injects
-- the LoRA stage and per-run prompts/seeds/dimensions. Content matches the
-- schema.sql seed rows.
--
-- Idempotent upsert on fixed primary keys: built-in rows are refreshed to
-- this text on every startup, user rows are never touched. updatedAt is
-- assigned its current value so a refresh does not reorder the
-- newest-built-in-per-triggerType lookup.
INSERT INTO comfyui_workflow (workflowId, name, description, workflowJson, triggerType, defaultParams, isBuiltIn) VALUES
('b0000000-0000-4000-8000-000000000001', 'Built-in character portrait', 'Phase 1 character portrait template. Standard node graph. The builder injects the LoRA stage and per-run prompts.', '{"1":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":""}},"2":{"class_type":"CLIPTextEncode","inputs":{"text":"photorealistic portrait, realistic skin texture, natural facial features, highly detailed, sharp focus","clip":["1",1]}},"3":{"class_type":"CLIPTextEncode","inputs":{"text":"low quality, blurry, deformed, disfigured, bad anatomy, watermark, text, anime, cartoon, illustration, painting, 3d render, cgi, stylized, sketch, drawing, flat color","clip":["1",1]}},"4":{"class_type":"EmptyLatentImage","inputs":{"width":1024,"height":1024,"batch_size":1}},"5":{"class_type":"KSampler","inputs":{"model":["1",0],"positive":["2",0],"negative":["3",0],"latent_image":["4",0],"seed":0,"steps":20,"cfg":7.0,"sampler_name":"euler_ancestral","scheduler":"normal","denoise":1.0}},"6":{"class_type":"VAEDecode","inputs":{"samples":["5",0],"vae":["1",2]}},"7":{"class_type":"SaveImage","inputs":{"images":["6",0],"filename_prefix":"chatllm_portrait"}}}', 'character_portrait', '{"width":1024,"height":1024,"steps":20,"cfg":7,"sampler":"euler_ancestral","lora":""}', TRUE)
ON DUPLICATE KEY UPDATE
    name = IF(isBuiltIn, VALUES(name), name),
    description = IF(isBuiltIn, VALUES(description), description),
    workflowJson = IF(isBuiltIn, VALUES(workflowJson), workflowJson),
    defaultParams = IF(isBuiltIn, VALUES(defaultParams), defaultParams),
    updatedAt = updatedAt;

INSERT INTO comfyui_workflow (workflowId, name, description, workflowJson, triggerType, defaultParams, isBuiltIn) VALUES
('b0000000-0000-4000-8000-000000000002', 'Built-in scene background', 'Phase 1 background template: environment only, no people in frame. Weather, time, and mood tags come from the conversation world state.', '{"1":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":""}},"2":{"class_type":"CLIPTextEncode","inputs":{"text":"photorealistic landscape, natural environment, atmospheric lighting, highly detailed, sharp focus","clip":["1",1]}},"3":{"class_type":"CLIPTextEncode","inputs":{"text":"low quality, blurry, people, person, human, character, figure, watermark, text, anime, cartoon, illustration, painting, 3d render, cgi, stylized, sketch, drawing, flat color","clip":["1",1]}},"4":{"class_type":"EmptyLatentImage","inputs":{"width":1344,"height":768,"batch_size":1}},"5":{"class_type":"KSampler","inputs":{"model":["1",0],"positive":["2",0],"negative":["3",0],"latent_image":["4",0],"seed":0,"steps":20,"cfg":7.0,"sampler_name":"euler_ancestral","scheduler":"normal","denoise":1.0}},"6":{"class_type":"VAEDecode","inputs":{"samples":["5",0],"vae":["1",2]}},"7":{"class_type":"SaveImage","inputs":{"images":["6",0],"filename_prefix":"chatllm_scene"}}}', 'scene_change', '{"width":1344,"height":768,"steps":20,"cfg":7,"sampler":"euler_ancestral","lora":""}', TRUE)
ON DUPLICATE KEY UPDATE
    name = IF(isBuiltIn, VALUES(name), name),
    description = IF(isBuiltIn, VALUES(description), description),
    workflowJson = IF(isBuiltIn, VALUES(workflowJson), workflowJson),
    defaultParams = IF(isBuiltIn, VALUES(defaultParams), defaultParams),
    updatedAt = updatedAt;
