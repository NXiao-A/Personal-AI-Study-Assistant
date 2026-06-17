package com.ai.kit.mapper;

import com.ai.kit.entity.ChatHistory;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatHistoryMapper extends BaseMapper<ChatHistory> {

    @Select("SELECT * FROM t_chat_history WHERE library_id = #{libraryId} AND employee_id = #{employeeId} AND doc_id = #{docId} ORDER BY create_time ASC")
    List<ChatHistory> findByLibraryEmployeeAndDoc(String libraryId, String employeeId, Long docId);

    @Select("SELECT COUNT(*) FROM t_chat_history WHERE doc_id = #{docId}")
    int countByDocId(Long docId);
}
