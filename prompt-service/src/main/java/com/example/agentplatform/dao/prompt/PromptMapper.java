package com.example.agentplatform.dao.prompt;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

@Mapper
public interface PromptMapper {
    @Update("CREATE TABLE IF NOT EXISTS prompt_template (id VARCHAR(64) PRIMARY KEY, scene VARCHAR(128) NOT NULL, name VARCHAR(255) NOT NULL, description TEXT, status VARCHAR(32) NOT NULL, active_version_id VARCHAR(64), owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE', create_time DATETIME NOT NULL, update_time DATETIME NOT NULL, INDEX idx_scene(scene), INDEX idx_prompt_owner(owner_user_id, scene, update_time))")
    void createTemplateTable();

    @Update("CREATE TABLE IF NOT EXISTS prompt_template_version (id VARCHAR(64) PRIMARY KEY, template_id VARCHAR(64) NOT NULL, version_no INT NOT NULL, content MEDIUMTEXT NOT NULL, variables JSON, status VARCHAR(32) NOT NULL, create_time DATETIME NOT NULL, INDEX idx_template_id(template_id))")
    void createVersionTable();

    @Update("CREATE TABLE IF NOT EXISTS prompt_call_log (id VARCHAR(64) PRIMARY KEY, template_id VARCHAR(64), version_id VARCHAR(64), scene VARCHAR(128), owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', variables_json JSON, rendered_prompt MEDIUMTEXT, caller VARCHAR(128), success BOOLEAN, latency_ms BIGINT, create_time DATETIME NOT NULL, INDEX idx_scene(scene), INDEX idx_template_id(template_id), INDEX idx_prompt_log_owner(owner_user_id, create_time))")
    void createCallLogTable();

    @Update("ALTER TABLE prompt_template DROP INDEX uk_scene")
    void dropSceneUniqueIndexIfExists();

    @Update("ALTER TABLE prompt_template ADD COLUMN owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user'")
    void addTemplateOwnerUserIdColumnIfMissing();

    @Update("ALTER TABLE prompt_template ADD COLUMN visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'")
    void addTemplateVisibilityColumnIfMissing();

    @Update("ALTER TABLE prompt_call_log ADD COLUMN owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user'")
    void addCallLogOwnerUserIdColumnIfMissing();

    @Insert("INSERT INTO prompt_template(id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time) VALUES(#{id},#{scene},#{name},#{description},#{status},#{activeVersionId},#{ownerUserId},#{visibility},#{createTime},#{updateTime})")
    void insertTemplate(PromptTemplateRow row);

    @Insert("INSERT INTO prompt_template_version(id,template_id,version_no,content,variables,status,create_time) VALUES(#{id},#{templateId},#{versionNo},#{content},#{variablesJson},#{status},#{createTime})")
    void insertVersion(PromptVersionRow row);

    @Update("UPDATE prompt_template SET active_version_id=#{versionId},update_time=#{updateTime} WHERE id=#{templateId} AND owner_user_id=#{ownerUserId}")
    int activateVersion(@Param("templateId") String templateId, @Param("ownerUserId") String ownerUserId, @Param("versionId") String versionId, @Param("updateTime") Timestamp updateTime);

    @Update("UPDATE prompt_template_version SET status = CASE WHEN id=#{versionId} THEN 'ACTIVE' ELSE 'INACTIVE' END WHERE template_id=#{templateId}")
    void markActiveVersion(@Param("templateId") String templateId, @Param("versionId") String versionId);

    @Update("UPDATE prompt_template SET status=#{status},update_time=#{updateTime} WHERE id=#{templateId} AND owner_user_id=#{ownerUserId}")
    int updateTemplateStatus(@Param("templateId") String templateId, @Param("ownerUserId") String ownerUserId, @Param("status") String status, @Param("updateTime") Timestamp updateTime);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE owner_user_id=#{ownerUserId} AND (#{scene} IS NULL OR #{scene}='' OR scene=#{scene}) ORDER BY update_time DESC")
    List<Map<String, Object>> templates(@Param("ownerUserId") String ownerUserId, @Param("scene") String scene);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE id=#{templateId} AND owner_user_id=#{ownerUserId}")
    Map<String, Object> template(@Param("templateId") String templateId, @Param("ownerUserId") String ownerUserId);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE id=#{templateId}")
    Map<String, Object> templateById(@Param("templateId") String templateId);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE (#{scene} IS NULL OR #{scene}='' OR scene=#{scene}) ORDER BY update_time DESC LIMIT 200")
    List<Map<String, Object>> allTemplates(@Param("scene") String scene);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE scene=#{scene} AND status='ACTIVE' AND owner_user_id=#{ownerUserId} ORDER BY update_time DESC, create_time DESC, id DESC LIMIT 1")
    Map<String, Object> activeTemplateByScene(@Param("ownerUserId") String ownerUserId, @Param("scene") String scene);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE scene=#{scene} AND owner_user_id=#{ownerUserId} LIMIT 1")
    Map<String, Object> templateByScene(@Param("ownerUserId") String ownerUserId, @Param("scene") String scene);

    @Select("SELECT id,scene,name,description,status,active_version_id,owner_user_id,visibility,create_time,update_time FROM prompt_template WHERE scene=#{scene} AND status='ACTIVE' AND owner_user_id IN (#{ownerUserId}, 'system') ORDER BY CASE WHEN owner_user_id=#{ownerUserId} THEN 0 ELSE 1 END, update_time DESC, create_time DESC, id DESC LIMIT 1")
    Map<String, Object> activeTemplateBySceneForRender(@Param("ownerUserId") String ownerUserId, @Param("scene") String scene);

    @Select("SELECT id,template_id,version_no,content,variables,status,create_time FROM prompt_template_version WHERE template_id=#{templateId} ORDER BY version_no DESC")
    List<Map<String, Object>> versions(@Param("templateId") String templateId);

    @Select("SELECT id,template_id,version_no,content,variables,status,create_time FROM prompt_template_version WHERE id=#{versionId}")
    Map<String, Object> version(@Param("versionId") String versionId);

    @Select("SELECT id,template_id,version_no,content,variables,status,create_time FROM prompt_template_version WHERE id=#{versionId} AND template_id=#{templateId}")
    Map<String, Object> versionOfTemplate(@Param("templateId") String templateId, @Param("versionId") String versionId);

    @Select("SELECT COALESCE(MAX(version_no),0) FROM prompt_template_version WHERE template_id=#{templateId}")
    int maxVersionNo(@Param("templateId") String templateId);

    @Insert("INSERT INTO prompt_call_log(id,template_id,version_id,scene,owner_user_id,variables_json,rendered_prompt,caller,success,latency_ms,create_time) VALUES(#{id},#{templateId},#{versionId},#{scene},#{ownerUserId},#{variablesJson},#{renderedPrompt},#{caller},#{success},#{latencyMs},#{createTime})")
    void insertCallLog(PromptCallLogRow row);

    @Select("SELECT id,template_id,version_id,scene,owner_user_id,caller,success,latency_ms,create_time FROM prompt_call_log WHERE owner_user_id=#{ownerUserId} AND (#{templateId} IS NULL OR #{templateId}='' OR template_id=#{templateId}) ORDER BY create_time DESC LIMIT 100")
    List<Map<String, Object>> callLogs(@Param("ownerUserId") String ownerUserId, @Param("templateId") String templateId);

    @Select("SELECT id,template_id,version_id,scene,owner_user_id,caller,success,latency_ms,create_time FROM prompt_call_log WHERE (#{templateId} IS NULL OR #{templateId}='' OR template_id=#{templateId}) ORDER BY create_time DESC LIMIT 100")
    List<Map<String, Object>> allCallLogs(@Param("templateId") String templateId);
}
