package com.nns.job.system.db.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Setter
@Getter
@Entity
@Table(name = "JOB_GROUP")
@NoArgsConstructor
public class JobGroupEntity {

    /** Code of the group created by the V1 migration; jobs are registered in it by default. */
    public static final String DEFAULT_CODE = "DEFAULT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "CODE", nullable = false, unique = true)
    private String code;

    @Column(name = "NAME", nullable = false)
    private String name;
}
