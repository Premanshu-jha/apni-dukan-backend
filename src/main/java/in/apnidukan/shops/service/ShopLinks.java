package in.apnidukan.shops.service;

import in.apnidukan.common.context.SalonLinks;
import in.apnidukan.shops.repo.ShopRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** Finds the shop a short link names. */
@Service
public class ShopLinks implements SalonLinks {

    private final ShopRepository shops;

    public ShopLinks(ShopRepository shops) {
        this.shops = shops;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, UUID> live() {
        return shops.liveSalonLinks().stream().collect(Collectors.toMap(l -> (String) l[0], l -> (UUID) l[1]));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> find(String code) {
        return shops.findIdByLinkCode(code);
    }

    @Override
    @Transactional(readOnly = true)
    public long number(UUID shopId) {
        return shops.findNumberById(shopId);
    }
}
