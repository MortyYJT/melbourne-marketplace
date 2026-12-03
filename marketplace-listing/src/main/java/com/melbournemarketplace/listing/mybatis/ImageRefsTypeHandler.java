package com.melbournemarketplace.listing.mybatis;

import java.sql.*;
import java.util.List;
import org.apache.ibatis.type.*;

@MappedTypes(List.class)
@MappedJdbcTypes(value = JdbcType.ARRAY, includeNullJdbcType = true)
public class ImageRefsTypeHandler extends BaseTypeHandler<List<String>> {
    public void setNonNullParameter(PreparedStatement statement, int index, List<String> value, JdbcType type)
            throws SQLException {
        statement.setArray(index, statement.getConnection().createArrayOf("text", value.toArray(String[]::new)));
    }
    public List<String> getNullableResult(ResultSet result, String column) throws SQLException {
        return read(result.getArray(column));
    }
    public List<String> getNullableResult(ResultSet result, int column) throws SQLException {
        return read(result.getArray(column));
    }
    public List<String> getNullableResult(CallableStatement statement, int column) throws SQLException {
        return read(statement.getArray(column));
    }
    private List<String> read(Array array) throws SQLException {
        try { return List.of((String[]) array.getArray()); }
        finally { array.free(); }
    }
}
