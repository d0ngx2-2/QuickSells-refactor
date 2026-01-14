package com.example.quicksells.domain.item.dto.response;

import com.example.quicksells.domain.item.dto.dto.ItemDto;
import com.example.quicksells.domain.item.dto.dto.ItemInfoDto;
import com.example.quicksells.domain.item.entity.Item;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public class ItemCreatedResponse {
    private final Long id;
    private final Long userId;
    private final ItemInfoDto user;

    public static ItemCreatedResponse from(Item item) {
        return new ItemCreatedResponse(item.getId(), item.getUser().getId(),
                new ItemInfoDto(item.getName(), item.getHopePrice(), item.getDescription(), item.getImage(), item.isStatus(), item.getUser().getRole(), item.getCreatedAt()));
    }
}
